package cloud.apistudio

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What goes into a problem report. */
public data class ReportOptions @JvmOverloads constructor(
    /** What the user said went wrong. */
    val note: String? = null,
    /** Only the last this many milliseconds; null for everything stored. */
    val sinceMs: Long? = null,
    /** API calls to include with request and response, at most 50. */
    val maxApiLogs: Int = MAX_REPORT_API_CALLS,
    /** Set false to leave request and response bodies out. */
    val includeBodies: Boolean = true,
    /** More of your app's details, on top of [ActivityTrailOptions.reportContext]. */
    val extra: Map<String, Any?> = emptyMap(),
)

/** A problem report, ready to send to your support or development team. */
public class SupportReport internal constructor(
    /** The whole report as one PDF file. */
    public val pdf: ByteArray,
    public val text: String,
    /** Every detail, machine-readable. */
    public val json: String,
    /** The main problems, most important first. */
    public val findings: List<String>,
    /** E.g. `api_studio_report_20261214_104201.pdf`. */
    public val fileName: String,
    public val apiCalls: Int,
    public val failedApiCalls: Int,
    public val crashes: Int,
)

internal enum class BlockKind { TITLE, HEADING, TEXT, BULLET, CODE }

internal class Block(val kind: BlockKind, val text: String)

internal class ReportContent(
    val blocks: List<Block>,
    val json: JSONObject,
    val findings: List<String>,
    val apiCalls: Int,
    val failedApiCalls: Int,
    val crashes: Int,
) {
    val text: String
        get() = blocks.joinToString("\n") {
            when (it.kind) {
                BlockKind.TITLE -> "API Studio: ${it.text}\n${"=".repeat(60)}"
                BlockKind.HEADING -> "\n${it.text.uppercase()}\n${"-".repeat(60)}"
                BlockKind.BULLET -> "• ${it.text}"
                else -> it.text
            }
        }
}

/** Builds a report from the trail. Pure JVM, mirrors the Flutter and JS SDKs. */
internal class ReportBuilder(
    trail: List<JSONObject>,
    storedCalls: List<JSONObject>,
    /** `session_id`, `app`, `device`, `user`, `sdk`, `custom`. */
    private val context: JSONObject,
    private val options: ReportOptions,
    private val now: Long,
) {
    private class Launch(
        val session: String, val start: Long, val end: Long, val events: Int, val crashes: Int,
        val failedCalls: Int, val lastScreen: String?, val ended: String,
    )

    private class Screen(val name: String) {
        var visits = 0
        var timeMs = 0L
        var taps = 0
        var calls = 0
        var failedCalls = 0
        var crashes = 0
    }

    private val from = options.sinceMs?.takeIf { it > 0 }?.let { now - it }
    private val entries = trail.filter { from == null || it.time() >= from }.map { it.copy() }
    private val outages = offlinePeriods()
    private val calls = storedCalls.filter { from == null || it.time() >= from }.reversed()
        .take(options.maxApiLogs.coerceIn(0, MAX_REPORT_API_CALLS)).map { it.copy() }
    private val crashes = entries.filter { it.category == "crash" }
    private val session = context.optString("session_id")
    private val launches = launches()
    private val screens = screens()

    init {
        entries.filter { it.isFailedCall && hadNoInternet(it, it.data) }.forEach { it.put("no_internet", true) }
        for (call in calls) {
            if (call.optString("status") == "error" && hadNoInternet(call, call)) call.put("no_internet", true)
            if (!options.includeBodies) listOf("request", "response").forEach { call.optJSONObject(it)?.remove("body") }
        }
    }

    fun build(): ReportContent {
        val findings = findings()
        val note = options.note?.trim()?.takeIf { it.isNotEmpty() }
        val json = JSONObject()
            .put(
                "report",
                JSONObject().put("format", "api_studio_support_report").put("version", 2).put("generated_at", iso(now))
                    .putIfNotNull("note", note).putIfNotNull("since", from?.let(::iso)).putIfNotNull("sdk", context.opt("sdk")),
            )
        for (key in listOf("app", "device", "user", "session_id", "custom")) json.putIfNotNull(key, context.opt(key))
        json.put("findings", JSONArray(findings))
            .put("launches", JSONArray(launches.map(::launchJson)))
            .put("screens", JSONArray(screens.map(::screenJson)))
            .put("timeline", JSONArray(entries))
            .put("crashes", JSONArray(crashes))
            .put("api_logs", JSONArray(calls))
        return ReportContent(layout(note, findings), json, findings, calls.size, calls.count { it.optString("status") == "error" }, crashes.size)
    }

    private val JSONObject.category: String get() = optString("category")
    private val JSONObject.message: String get() = optString("message")
    private val JSONObject.data: JSONObject? get() = optJSONObject("data")
    private val JSONObject.isFailedCall: Boolean get() = category == "http" && optString("level") == "error"
    private val JSONObject.target: String
        get() = data?.optString("to")?.takeIf { it.isNotEmpty() } ?: message.substringAfterLast("→ ").trim()

    /** When the internet was missing. An outage still open when a launch ends stops with its last entry. */
    private fun offlinePeriods(): List<LongRange> {
        val periods = ArrayList<LongRange>()
        var start: Long? = null
        var last = now
        var launch: String? = null
        fun close(to: Long) {
            start?.let { periods.add(it..maxOf(it, to)) }
            start = null
        }
        for (entry in entries) {
            val id = entry.optString("session_id")
            if (id != launch) {
                close(last)
                launch = id
            }
            val data = entry.data
            if (entry.category == "network" && data != null && data.has("online")) {
                if (data.optBoolean("online")) close(entry.time()) else if (start == null) start = entry.time()
            }
            last = entry.time()
        }
        close(now)
        return periods
    }

    private fun hadNoInternet(item: JSONObject, details: JSONObject?): Boolean {
        if (details == null || details.optInt("status_code") != 0) return false
        val start = item.time()
        val end = start + details.optLong("duration_ms")
        return outages.any { end >= it.first && start <= it.last }
    }

    private fun launches(): List<Launch> {
        val groups = ArrayList<MutableList<JSONObject>>()
        for (entry in entries) {
            val group = groups.lastOrNull()
            if (group != null && group[0].optString("session_id") == entry.optString("session_id")) group.add(entry)
            else groups.add(mutableListOf(entry))
        }
        return groups.map { group ->
            // A network check can finish just after the app was paused; it says nothing about the end.
            val last = group.lastOrNull { it.category != "network" } ?: group.last()
            val id = group[0].optString("session_id")
            Launch(
                id, group[0].time(), last.time(), group.size, group.count { it.category == "crash" }, group.count { it.isFailedCall },
                group.lastOrNull { it.category == "navigation" }?.target,
                // API calls and notes can still arrive in the background, so only these say where the app was.
                group.lastOrNull { it.category in setOf("app", "navigation", "tap") }?.message.let { state ->
                    when {
                        id == session -> "current"
                        last.category == "crash" -> "after_crash"
                        state == "App paused" -> "background"
                        state == null || state == "App started" -> "unknown"
                        else -> "in_use"
                    }
                },
            )
        }
    }

    /** Time on a screen leaves out time in the background. Most visited first. */
    private fun screens(): List<Screen> {
        val stats = LinkedHashMap<String, Screen>()
        fun of(name: String) = stats.getOrPut(name) { Screen(name) }
        var current: String? = null
        var enteredAt: Long? = null
        var last = 0L
        var launch: String? = null
        fun leave(at: Long) {
            val start = enteredAt
            val name = current
            if (start != null && name != null) of(name).timeMs += maxOf(0, at - start)
            enteredAt = null
        }
        for (entry in entries) {
            val at = entry.time()
            val id = entry.optString("session_id")
            if (id != launch) {
                leave(last)
                current = null
                launch = id
            }
            when (entry.category) {
                "navigation" -> {
                    leave(at)
                    current = entry.target
                    enteredAt = at
                    of(entry.target).visits++
                }
                "app" -> {
                    if (entry.message == "App paused") leave(at)
                    if (entry.message == "App resumed" && current != null) enteredAt = at
                }
                else -> entry.optString("screen").takeIf { it.isNotEmpty() }?.let(::of)?.run {
                    if (entry.category == "tap") taps++
                    if (entry.category == "http") calls++
                    if (entry.isFailedCall) failedCalls++
                    if (entry.category == "crash") crashes++
                }
            }
            last = at
        }
        leave(last)
        return stats.values.sortedWith(compareByDescending<Screen> { it.visits }.thenByDescending { it.timeMs })
    }

    private fun isEmptySuccess(call: JSONObject): Boolean {
        val status = call.optInt("status_code")
        if (!options.includeBodies || status !in 200..299 || status == 204 || call.optString("method") == "HEAD") return false
        val response = call.optJSONObject("response") ?: return false
        // A null body with an unknown or non-zero size was not read (binary).
        if (response.isNull("body")) return !response.isNull("size_bytes") && response.optLong("size_bytes") == 0L
        return when (val body = response.get("body")) {
            is JSONObject -> body.length() == 0
            is JSONArray -> body.length() == 0
            else -> body.toString().trim() in setOf("", "[]", "{}", "null", "\"\"")
        }
    }

    private fun findings(): List<String> {
        val out = ArrayList<String>()
        for (crash in crashes.reversed().take(MAX_FINDINGS)) {
            val kind = if (crash.data?.optBoolean("fatal") == true) "Crash" else if (crash.data?.optBoolean("handled") == true) "Reported error" else "Error"
            out += "$kind: ${crash.message}${on(crash.optString("screen"))} at ${local(crash.time())}"
        }
        if (crashes.size > MAX_FINDINGS) out += "…and ${crashes.size - MAX_FINDINGS} more crashes/errors."
        for (launch in launches.filter { it.ended == "in_use" }) {
            out += "App stopped while in use at ${local(launch.end)}${on(launch.lastScreen)}: no crash was caught, so likely a " +
                "native crash, ANR, out-of-memory kill or force stop."
        }
        if (outages.isNotEmpty()) {
            val failed = entries.count { it.optBoolean("no_internet") }
            out += "No internet ${if (outages.size == 1) "once" else "${outages.size} times"}, for about " +
                "${formatDuration(outages.sumOf { it.last - it.first })} in all" +
                (if (failed == 0) "." else ": $failed API ${if (failed == 1) "call" else "calls"} failed during that time.")
        }
        grouped(
            entries.filter { it.isFailedCall }.reversed().map {
                val status = it.data?.optInt("status_code") ?: 0
                Triple("${it.data?.optString("method")} ${it.data?.optString("url")} → ${if (status == 0) "no response" else status}", it.time(), it.data?.optString("error").orEmpty())
            },
            "failed", out,
        )
        grouped(
            calls.filter(::isEmptySuccess).map { Triple("${it.optString("method")} ${it.optString("url").substringBefore('?')} → ${it.optInt("status_code")}", it.time(), "") },
            "returned no data", out,
        )
        if (out.isEmpty()) out += "No crashes, failed API calls, empty responses or unexpected stops in this period."
        if (screens.none { it.visits > 0 }) out += "Setup: no screens recorded. Call ApiStudio.trackScreen(name)."
        return out
    }

    /** [items] are key, time, error; newest first. */
    private fun grouped(items: List<Triple<String, Long, String>>, what: String, out: MutableList<String>) {
        val groups = items.groupBy { it.first }.entries.sortedByDescending { it.value.size }
        for ((key, list) in groups.take(MAX_FINDINGS)) {
            val error = list[0].third
            out += "$key $what${if (list.size > 1) " ×${list.size}" else ""}, last at ${local(list[0].second)}${if (error.isEmpty()) "" else ": $error"}"
        }
        if (groups.size > MAX_FINDINGS) out += "…and ${groups.size - MAX_FINDINGS} more endpoints."
    }

    private fun on(screen: String?) = if (screen.isNullOrEmpty()) "" else " on $screen"

    private fun launchJson(launch: Launch) = JSONObject()
        .put("session_id", launch.session).put("started_at", iso(launch.start)).put("ended_at", iso(launch.end))
        .put("events", launch.events).put("crashes", launch.crashes).put("failed_api_calls", launch.failedCalls)
        .putIfNotNull("last_screen", launch.lastScreen).put("ended", launch.ended)

    private fun screenJson(screen: Screen) = JSONObject()
        .put("screen", screen.name).put("visits", screen.visits).put("time_on_screen_ms", screen.timeMs).put("taps", screen.taps)
        .put("api_calls", screen.calls).put("failed_api_calls", screen.failedCalls).put("crashes", screen.crashes)

    private fun fields(json: JSONObject?): String =
        json?.keys()?.asSequence()?.filter { !json.isNull(it) && json.get(it).toString().isNotEmpty() }?.joinToString("\n") { "$it: ${json.get(it)}" }.orEmpty()

    private fun layout(note: String?, findings: List<String>): List<Block> {
        val blocks = ArrayList<Block>()
        fun add(kind: BlockKind, text: String) {
            if (text.isNotEmpty()) blocks += Block(kind, text)
        }
        add(BlockKind.TITLE, "Problem report")
        if (note != null) add(BlockKind.TEXT, "“$note”")
        add(BlockKind.TEXT, "Made ${local(now)}, covering ${if (from == null) "everything stored on the device" else "the time since ${local(from)}"}.")
        add(BlockKind.HEADING, "Key findings")
        findings.forEach { add(BlockKind.BULLET, it) }
        context.optJSONObject("custom")?.takeIf { it.length() > 0 }?.let {
            add(BlockKind.HEADING, "App details")
            add(BlockKind.CODE, fields(it))
        }
        add(BlockKind.HEADING, "App, device and user")
        val sdk = context.optJSONObject("sdk")
        add(
            BlockKind.CODE,
            (listOf("app", "device", "user").map { fields(context.optJSONObject(it)) } +
                listOf("session: $session", "sdk: ${sdk?.optString("name")} ${sdk?.optString("version")}")).filter { it.isNotEmpty() }.joinToString("\n"),
        )
        add(BlockKind.HEADING, "Launches (${launches.size}, oldest first)")
        for (l in launches) {
            val ended = when (l.ended) {
                "current" -> "this report was made here"
                "background" -> "closed from the background"
                "after_crash" -> "ended right after a crash or error"
                "in_use" -> "STOPPED WHILE IN USE"
                else -> "end not known"
            }
            add(
                BlockKind.BULLET,
                "${local(l.start)} to ${local(l.end)}: ${l.events} events, ${l.crashes} crashes/errors, ${l.failedCalls} failed API calls" +
                    "${l.lastScreen?.let { ", last screen $it" }.orEmpty()}; $ended",
            )
        }
        add(BlockKind.HEADING, "Screens (${screens.size}, most visited first)")
        for (s in screens) {
            add(
                BlockKind.BULLET,
                "${s.name}: ${s.visits} visits, ${if (s.timeMs == 0L) "0s" else formatDuration(s.timeMs)}, ${s.taps} taps, " +
                    "${s.calls} API calls (${s.failedCalls} failed), ${s.crashes} crashes/errors",
            )
        }
        add(BlockKind.HEADING, "Timeline (${entries.size}, oldest first)")
        add(
            BlockKind.CODE,
            entries.joinToString("\n") { e ->
                "${local(e.time())}  ${e.category.padEnd(10)}  ${e.message}" +
                    e.optString("screen").let { if (it.isEmpty()) "" else "  [$it]" } + if (e.optBoolean("no_internet")) "  (no internet)" else ""
            },
        )
        if (crashes.isNotEmpty()) add(BlockKind.HEADING, "Crashes and errors (${crashes.size})")
        for (c in crashes) {
            add(BlockKind.TEXT, "${local(c.time())}${on(c.optString("screen"))}: ${c.message}")
            val details = c.data
            add(
                BlockKind.CODE,
                listOfNotNull(
                    details?.optString("stack_trace")?.takeIf { it.isNotEmpty() }?.trim(),
                    details?.opt("tags")?.let { "tags: $it" }, details?.opt("extra")?.let { "extra: $it" },
                ).joinToString("\n"),
            )
        }
        add(BlockKind.HEADING, "API calls (newest ${calls.size})")
        for (c in calls) {
            val status = c.optInt("status_code")
            add(
                BlockKind.TEXT,
                "${local(c.time())}  ${c.optString("method")} ${c.optString("url")} → ${if (status == 0) "no response" else status} " +
                    "(${c.optLong("duration_ms")} ms)${if (c.optBoolean("no_internet")) " (no internet)" else ""}",
            )
            val lines = ArrayList<String>()
            c.optString("error").takeIf { it.isNotEmpty() }?.let { lines += "error: $it" }
            for (name in listOf("request", "response")) {
                val part = c.optJSONObject(name) ?: continue
                part.optJSONObject("headers")?.takeIf { it.length() > 0 }?.let { lines += "$name headers: $it" }
                if (!part.has("body") || part.isNull("body")) continue
                val body = part.get("body")
                lines += "$name body: ${if (body is JSONObject) body.toString(2) else if (body is JSONArray) body.toString(2) else body}"
            }
            add(BlockKind.CODE, lines.joinToString("\n"))
        }
        return blocks
    }

    private fun local(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    private companion object {
        const val MAX_FINDINGS = 5
    }
}

internal fun reportFileName(now: Long): String =
    "api_studio_report_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))}.pdf"
