package cloud.apistudio

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TrailTest {
    private val sent = FakeTransport(202)

    private fun trailClient(
        dir: java.io.File? = null,
        apiKey: String = "",
        trail: ActivityTrailOptions? = ActivityTrailOptions(),
        configure: ApiStudioOptions.() -> Unit = {},
    ) = ApiStudioClient(
        apiKey = apiKey,
        options = ApiStudioOptions().apply { activityTrail = trail; app = AppInfo("Shop", "2.4.0", "118"); configure() },
        storageDir = dir, sdk = TEST_SDK, deviceProvider = { mapOf("os" to "android") }, transport = sent, connectivityFactory = { null },
    )

    private fun call(url: String, status: Int = 200, body: String = """{"ok":true}""") =
        RecordedRequest("GET", url, System.currentTimeMillis(), 5, statusCode = status, responseBody = captureText(body, body.length.toLong(), false))

    private fun ApiStudioClient.timeline() = buildReport(ReportOptions()).json.getJSONArray("timeline").objects()

    @Test fun `works without an API key and sends nothing`() {
        val client = trailClient()
        client.start()
        client.addBreadcrumb(Breadcrumb("navigation", "Cart"))
        client.addBreadcrumb(Breadcrumb("tap", "Tapped Pay"))
        client.recordRequest(call("https://shop.test/orders?token=sEcReT", 500))
        client.captureException(IllegalStateException("boom"))
        client.flush()
        val report = client.buildReport(ReportOptions(note = "Nothing loads"))
        client.close()
        assertTrue(sent.posts.isEmpty())
        assertEquals(0, client.logQueue.size + client.errorQueue.size)
        assertEquals(listOf("app", "navigation", "tap", "http", "crash"), report.json.getJSONArray("timeline").objects().map { it.getString("category") })
        assertTrue(report.findings[0], report.findings[0].startsWith("Reported error: java.lang.IllegalStateException: boom on Cart"))
        assertTrue(report.findings[1], report.findings[1].startsWith("GET https://shop.test/orders → 500 failed"))
        assertTrue(report.text.contains("“Nothing loads”"))
        assertFalse(report.json.toString().contains("sEcReT"))
    }

    @Test fun `is off by default`() {
        val client = trailClient(apiKey = "k", trail = null)
        assertNull(client.trail)
        assertThrows(IllegalStateException::class.java) { client.buildReport(ReportOptions()) }
    }

    @Test fun `still uploads with an API key`() {
        val client = trailClient(apiKey = "k")
        client.recordRequest(call("https://shop.test/a"))
        assertEquals(1, client.logQueue.size)
    }

    @Test fun `a fatal crash is on disk before the process dies, and the trail survives the restart`() {
        val dir = tempDir()
        val first = trailClient(dir)
        first.addBreadcrumb(Breadcrumb("navigation", "Cart"))
        first.recordCrash(Thread.currentThread(), IllegalStateException("dead"))
        val next = trailClient(dir)
        val report = next.buildReport(ReportOptions())
        assertTrue(report.findings[0], report.findings[0].startsWith("Crash: java.lang.IllegalStateException: dead on Cart"))
        assertEquals("after_crash", report.json.getJSONArray("launches").getJSONObject(0).getString("ended"))
        next.trail!!.clear()
        assertEquals(0, next.timeline().size)
        dir.deleteRecursively()
    }

    @Test fun `keeps the newest 50 calls and cuts long bodies`() {
        val client = trailClient(tempDir())
        repeat(120) { client.recordRequest(call("https://shop.test/$it", body = "x".repeat(20_000))) }
        val calls = client.buildReport(ReportOptions(maxApiLogs = 500)).json.getJSONArray("api_logs").objects()
        assertEquals(50, calls.size)
        assertEquals("https://shop.test/119", calls[0].getString("url"))
        assertTrue(calls[0].getJSONObject("response").getString("body").length < 8_100)
    }

    @Test fun `a half-written line does not lose the entries around it`() {
        val file = java.io.File(tempDir(), "trail.jsonl")
        val direct = java.util.concurrent.Executor { it.run() }
        JsonLines(file, 10, direct) { throw it }.add(JSONObject().put("i", 1))
        file.appendText("\n{\"i\":")
        val next = JsonLines(file, 10, direct) { throw it }
        next.add(JSONObject().put("i", 2))
        assertEquals(listOf(1, 2), next.read().map { it.getInt("i") })
        repeat(100) { next.add(JSONObject().put("i", it)) }
        assertEquals((90..99).toList(), next.read().map { it.getInt("i") })
        assertTrue(file.readLines().size < 80)
    }

    @Test fun `drops old entries and respects beforeSendLog`() {
        val client = trailClient { beforeSendLog = BeforeSend { null } }
        client.addBreadcrumb(Breadcrumb("log", "old", timestamp = iso(System.currentTimeMillis() - 8L * 86_400_000)))
        client.recordRequest(call("https://shop.test/private"))
        assertEquals(0, client.timeline().size)
    }

    @Test fun `redacts messages and app details, and survives a failing context`() {
        val client = trailClient(trail = ActivityTrailOptions().apply { reportContext = ReportContext { mapOf("last_sync" to "never", "password" to "hunter2") } })
        client.captureException(RuntimeException("""Bad reply {"token":"abc123"}"""))
        val report = client.buildReport(ReportOptions())
        assertFalse((report.text + report.json).contains(Regex("hunter2")))
        assertFalse(report.findings[0].contains("abc123"))
        assertTrue(report.text.contains("last_sync: never"))
        val failing = trailClient(trail = ActivityTrailOptions().apply { reportContext = ReportContext { error("db locked") } })
        assertTrue(failing.buildReport(ReportOptions()).text.contains("db locked"))
    }

    // ---- report ----

    private val t0 = parseIso("2026-12-14T10:00:00.000Z")!!

    private fun entry(second: Int, category: String, message: String, level: String? = null, vararg data: Pair<String, Any?>) =
        JSONObject().put("timestamp", iso(t0 + second * 1000L)).put("session_id", "s1").put("category", category).put("message", message)
            .putIfNotNull("level", level).putIfNotNull("data", data.toMap().ifEmpty { null })

    private fun report(session: String, vararg entries: JSONObject) =
        ReportBuilder(entries.toList(), emptyList(), JSONObject().put("session_id", session), ReportOptions(), t0 + 100_000).build()

    @Test fun `tells an app that stopped in use from one closed in the background`() {
        assertTrue(report("s2", entry(0, "app", "App resumed"), entry(1, "tap", "Tapped Pay")).findings[0].startsWith("App stopped while in use"))
        for (quiet in listOf(
            report("s2", entry(0, "tap", "Tapped Pay"), entry(2, "app", "App paused"), entry(3, "http", "GET /sync 200")),
            report("s2", entry(0, "app", "App started"), entry(1, "http", "GET /push 200")),
        )) assertTrue(quiet.findings[0], quiet.findings[0].startsWith("No crashes"))
    }

    @Test fun `marks calls that failed while the internet was missing, and times screens without the background`() {
        val failed = arrayOf<Pair<String, Any?>>("method" to "GET", "url" to "/a", "status_code" to 0, "duration_ms" to 10)
        val report = report(
            "s1", entry(0, "navigation", "Cart", null, "to" to "Cart"), entry(1, "network", "No internet", null, "online" to false),
            entry(5, "http", "GET /a failed", "error", *failed), entry(10, "app", "App paused"), entry(21, "network", "Internet back", null, "online" to true),
            entry(50, "app", "App resumed"), entry(55, "http", "GET /a failed", "error", *failed),
        )
        assertEquals("No internet once, for about 20s in all: 1 API call failed during that time.", report.findings[0])
        assertEquals(15_000, report.json.getJSONArray("screens").getJSONObject(0).getInt("time_on_screen_ms"))
    }

    @Test fun `notes an outage once, and when the internet is back`() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val trail = ActivityTrail(ActivityTrailOptions(), "s1", Redactor(), null, executor) { throw it }
        var reachable = false
        val tracker = ConnectivityTracker(trail, executor, { "Wi-Fi" }, { reachable })
        val settle = { executor.submit {}.get(5, TimeUnit.SECONDS) }
        tracker.onApiCall("https://shop.test/a", 0, false, System.currentTimeMillis())
        tracker.onApiCall("https://shop.test/b", 0, false, System.currentTimeMillis())
        settle()
        assertEquals("not working", tracker.state)
        reachable = true
        tracker.onApiCall("https://shop.test/a", 200, false, System.currentTimeMillis())
        settle()
        tracker.onApiCall("https://shop.test/a", 0, false, System.currentTimeMillis())
        settle()
        val messages = trail.readEntries().map { it.getString("message") }
        assertEquals("No internet, although connected to Wi-Fi", messages[0])
        assertEquals("Internet back (Wi-Fi) after about 1s", messages[1])
        assertEquals("Internet was working (Wi-Fi) when the call to shop.test got no response", messages[2])
        assertEquals(3, messages.size)
        tracker.stop()
    }
}
