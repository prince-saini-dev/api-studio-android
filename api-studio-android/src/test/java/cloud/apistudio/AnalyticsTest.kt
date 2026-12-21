package cloud.apistudio

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalyticsTest {
    private val transport = FakeTransport(201)
    private var now = 1_766_311_200_000L // 2025-12-21T10:00:00Z
    private var client: ApiStudioClient? = null

    @After
    fun tearDown() {
        client?.close()
    }

    private fun start(configure: ApiStudioOptions.() -> Unit = {}): ApiStudioClient =
        testClient(transport = transport, storageDir = tempDir(), clock = { now }) {
            analytics = true
            configure()
        }.also {
            client = it
            it.start()
        }

    private fun events(): List<JSONObject> {
        client?.close()
        client = null
        return transport.posts
            .filter { it.first.endsWith("/api/v1/analytics/events") }
            .flatMap { (_, body) -> body.getJSONArray("events").let { a -> (0 until a.length()).map(a::getJSONObject) } }
    }

    @Test
    fun `sends a session, screens and the app's own events`() {
        val client = start()
        client.trackScreen("HomeActivity")
        client.trackEvent("purchase", mapOf("plan" to "pro", "amount" to 499))

        val events = events()
        assertEquals(listOf("session_start", "screen_view", "purchase"), events.map { it.getString("event_name") })
        assertEquals("android", events[0].getJSONObject("parameters").getString("sdk"))
        assertEquals("HomeActivity", events[1].getString("screen_name"))
        assertEquals("HomeActivity", events[2].getString("screen_name"))
        assertEquals("pro", events[2].getJSONObject("parameters").getString("plan"))
        assertEquals(499, events[2].getJSONObject("parameters").getInt("amount"))
        val session = events[0].getString("session_id")
        val user = events[0].getString("anonymous_user_id")
        for (event in events) {
            assertEquals(session, event.getString("session_id"))
            assertEquals(user, event.getString("anonymous_user_id"))
            assertEquals("2025-12-21T10:00:00.000Z", event.getString("timestamp"))
            assertTrue(event.getString("id").isNotEmpty())
        }
    }

    @Test
    fun `the anonymous user is the install id and stays the same across launches`() {
        val dir = tempDir()
        val first = testClient(transport = transport, storageDir = dir) { analytics = true }.apply { start() }
        first.close()
        val second = testClient(transport = transport, storageDir = dir) { analytics = true }.apply { start() }
        second.close()
        val users = transport.posts.flatMap { (_, body) ->
            body.getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("anonymous_user_id") } }
        }.toSet()
        assertEquals(1, users.size)
    }

    @Test
    fun `sends nothing when turned off`() {
        val client = start { analytics = false }
        client.trackEvent("purchase")
        assertTrue(events().isEmpty())
    }

    @Test
    fun `ignores a repeat of the screen on top and empty names`() {
        val client = start()
        client.trackScreen("Home")
        client.trackScreen("Home")
        client.trackScreen("  ")
        client.trackScreen("Cart")
        client.trackScreen("Home")
        client.trackEvent("   ")
        val screens = events().filter { it.getString("event_name") == "screen_view" }.map { it.getString("screen_name") }
        assertEquals(listOf("Home", "Cart", "Home"), screens)
    }

    @Test
    fun `a new session starts only after 30 minutes in the background`() {
        val client = start()
        val first = client.analytics.sessionId
        client.onBackground()
        now += 10 * 60 * 1_000L
        client.onForeground()
        assertEquals(first, client.analytics.sessionId)

        client.onBackground()
        now += 30 * 60 * 1_000L
        client.onForeground()
        assertNotEquals(first, client.analytics.sessionId)
        assertEquals(2, events().count { it.getString("event_name") == "session_start" })
    }

    @Test
    fun `parameters are cleaned`() {
        val params = cleanAnalyticsParameters(
            linkedMapOf<String, Any?>(
                "n" to 3, "b" to true, "nil" to null, "inf" to Double.POSITIVE_INFINITY,
                "long" to "x".repeat(600), "list" to listOf(1, 2), "  " to "dropped",
            ) + (0 until 30).associate { "k$it" to it },
        )
        assertEquals(ANALYTICS_MAX_PARAMETERS, params.length())
        assertEquals(3, params.getInt("n"))
        assertTrue(params.getBoolean("b"))
        assertTrue(params.isNull("nil"))
        assertTrue(params.isNull("inf"))
        assertEquals(500, params.getString("long").length)
        assertEquals("[1, 2]", params.getString("list"))
        assertFalse(params.has("  "))
    }

    @Test
    fun `events stay queued after a server error`() {
        val failing = FakeTransport(503)
        val client = testClient(transport = failing, storageDir = tempDir()) { analytics = true }
        client.start()
        client.trackEvent("a")
        client.close()
        assertTrue(failing.posts.isNotEmpty())
        assertEquals(2, client.analyticsQueue.size)
    }

    @Test
    fun `rejected events are dropped`() {
        val rejecting = FakeTransport(422)
        val client = testClient(transport = rejecting, storageDir = tempDir()) { analytics = true }
        client.start()
        client.trackEvent("a")
        client.close()
        assertEquals(0, client.analyticsQueue.size)
    }
}
