package cloud.apistudio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executor

/** Your app's own details for a problem report (last sync, pending orders, …). Called on a background thread. */
public fun interface ReportContext {
    public fun collect(): Map<String, Any?>
}

/**
 * Settings for the activity trail: an on-device record of screens, taps, API calls, app pauses,
 * internet outages and crashes, kept across launches. Problem reports are built from it. Nothing in
 * it leaves the device until the user shares a report. Turn it on with `options.activityTrail`.
 */
public class ActivityTrailOptions {
    /** Entries kept, across launches; the oldest go first. */
    public var maxEntries: Int = 2000

    /** Entries older than this are left out and deleted. Default 7 days. */
    public var maxAgeMs: Long = 7L * 24 * 60 * 60 * 1000

    /** Records each activity that comes to the front as a screen. Use [ApiStudio.trackScreen] for fragments and Compose. */
    public var trackActivities: Boolean = true

    /** Records taps on clickable views. Use [ApiStudio.trackTap] for Compose and dialogs. */
    public var trackTaps: Boolean = true

    /**
     * Uses a tapped view's visible text as its label. Turn it off if your lists show personal data;
     * taps are then labelled by view id and type only. Typed text is never recorded.
     */
    public var recordTapText: Boolean = true

    /**
     * Notes when the internet was missing. Checked only when an API call gets no response and, while
     * offline with the app open, every 10 to 60 s. A check opens a connection to your API's host,
     * `cloudflare.com` and `8.8.8.8` without sending data.
     */
    public var trackConnectivity: Boolean = true

    /** Added to every report, redacted like request bodies. Gets 3 seconds; a failure is noted in the report. */
    public var reportContext: ReportContext? = null
}

/** API calls kept for a report. A report never holds more. */
internal const val MAX_REPORT_API_CALLS = 50
private const val MAX_TRAIL_STACK = 20_000
private const val MAX_REPORT_BODY = 8_000

/** The stored trail. No Android dependencies, so it is unit tested on the JVM. */
internal class ActivityTrail(
    val options: ActivityTrailOptions,
    private val sessionId: String,
    private val redactor: Redactor,
    dir: File?,
    writer: Executor,
    onError: (Throwable) -> Unit,
) {
    private val entries = JsonLines(dir?.let { File(it, "trail.jsonl") }, maxOf(1, options.maxEntries), writer, onError)
    private val calls = JsonLines(dir?.let { File(it, "trail_calls.jsonl") }, MAX_REPORT_API_CALLS, writer, onError)

    @Volatile var currentScreen: String? = null
        private set

    fun record(category: String, message: String, level: String? = null, data: Map<String, Any?>? = null, timestamp: String? = null) {
        val json = JSONObject()
            .put("timestamp", timestamp?.takeIf { parseIso(it) != null } ?: isoNow())
            .put("session_id", sessionId)
            .put("category", category)
            .put("message", redactor.redactText(message).cut(MAX_BREADCRUMB_MESSAGE))
            .putIfNotNull("level", level)
        if (category != "navigation") json.putIfNotNull("screen", currentScreen)
        if (data != null) {
            val redacted = toJsonValue(redactor.redactBody(data)) as JSONObject
            for (key in redacted.keys().asSequence().toList()) {
                (redacted.opt(key) as? String)?.let { redacted.put(key, redactor.redactText(it)) }
            }
            json.put("data", redacted)
        }
        entries.add(json)
    }

    /** Anything after `?` is dropped: a route can carry personal data. */
    @Synchronized
    fun screen(name: String, timestamp: String? = null) {
        val to = name.substringBefore('?')
        val from = currentScreen
        if (to.isEmpty() || to == from) return
        currentScreen = to
        record("navigation", if (from == null) to else "$from → $to", data = mapOf("from" to from, "to" to to), timestamp = timestamp)
    }

    /** [log] is the finished, redacted API log. */
    fun apiCall(log: JSONObject) {
        val path = log.getString("url").substringBefore('?')
        val status = log.optInt("status_code")
        val data = linkedMapOf<String, Any?>(
            "method" to log.getString("method"), "url" to path, "status_code" to status, "duration_ms" to log.optLong("duration_ms"),
        )
        log.optString("error", "").takeIf { it.isNotEmpty() }?.let { data["error"] = it.take(200) }
        record(
            "http", "${log.getString("method")} $path ${if (status == 0) "failed" else status.toString()}",
            level = when (log.optString("status")) { "success" -> "info"; "cancelled" -> "warning"; else -> "error" },
            data = data, timestamp = log.getString("timestamp"),
        )
        val stored = JSONObject()
        for (key in log.keys()) if (key !in CONTEXT_KEYS) stored.put(key, log.get(key))
        for (part in listOf("request", "response")) {
            val source = log.optJSONObject(part) ?: continue
            val copy = JSONObject()
            for (key in source.keys()) copy.put(key, source.get(key))
            val body = source.opt("body")
            if (body != null && body != JSONObject.NULL) {
                val text = body.toString()
                if (text.length > MAX_REPORT_BODY) {
                    copy.put("body", "${text.take(MAX_REPORT_BODY)}…[cut for the report: ${text.length} characters in all]")
                }
            }
            stored.put(part, copy)
        }
        calls.add(stored)
    }

    /** [event] is the finished error event. */
    fun crash(event: JSONObject) {
        val type = event.getString("exception_type")
        val message = event.optString("message", "")
        val fatal = event.optBoolean("fatal")
        record(
            "crash", if (message.isEmpty()) type else "$type: $message",
            level = if (fatal) "fatal" else "error",
            data = linkedMapOf(
                "exception_type" to type, "fatal" to fatal, "handled" to event.optBoolean("handled"),
                "stack_trace" to event.optString("stack_trace", "").cut(MAX_TRAIL_STACK),
                "tags" to event.opt("tags"), "extra" to event.opt("extra"),
            ).filterValues { it != null && it != "" },
            timestamp = event.getString("timestamp"),
        )
    }

    fun readEntries(): List<JSONObject> = recent(entries)

    fun readCalls(): List<JSONObject> = recent(calls)

    private fun recent(lines: JsonLines): List<JSONObject> {
        val cutoff = System.currentTimeMillis() - options.maxAgeMs
        return lines.read().filter { it.time() >= cutoff }.sortedBy { it.time() }
    }

    /** Deletes what is older than [ActivityTrailOptions.maxAgeMs]. */
    fun prune() {
        val cutoff = System.currentTimeMillis() - options.maxAgeMs
        entries.retain { it.time() >= cutoff }
        calls.retain { it.time() >= cutoff }
    }

    /** Writes on the calling thread; the crash handler uses it before the process dies. */
    fun flushNow() {
        entries.flushNow()
        calls.flushNow()
    }

    fun clear() {
        entries.clear()
        calls.clear()
    }

    private companion object {
        /** The same for every call; the report states it once. */
        val CONTEXT_KEYS = setOf("device", "app", "user", "sdk")
    }
}

/**
 * A list of JSON objects in a file, one per line, so adding one is a short append instead of a
 * rewrite. Without a [file] it stays in memory.
 */
internal class JsonLines(
    private val file: File?,
    private val max: Int,
    private val writer: Executor,
    private val onError: (Throwable) -> Unit,
) {
    private val fileLock = Any()
    private val pending = ArrayList<String>() // guarded by itself
    private var stored = -1 // lines in the file; -1 until counted

    fun add(item: JSONObject) {
        val line = item.toString()
        val schedule = synchronized(pending) {
            pending.add(line)
            if (file == null) while (pending.size > max) pending.removeAt(0)
            pending.size == 1
        }
        if (file == null || !schedule) return
        try {
            writer.execute { flushNow() }
        } catch (error: Throwable) {
            onError(error)
        }
    }

    fun flushNow() {
        if (file == null) return
        synchronized(fileLock) {
            try {
                val lines = synchronized(pending) { ArrayList(pending).also { pending.clear() } }
                if (lines.isEmpty()) return
                if (stored < 0) stored = if (file.exists()) file.useLines { it.count() } else 0
                file.parentFile?.mkdirs()
                // The leading line break ends a line that a dying process left half-written.
                FileOutputStream(file, true).use { out -> out.write(lines.joinToString("") { "\n$it" }.toByteArray()) }
                stored += lines.size
                if (stored > max + maxOf(50, max / 10)) rewrite(readLines().takeLast(max))
            } catch (error: Throwable) {
                onError(error)
            }
        }
    }

    /** Everything kept, in the order it was added. Unreadable lines are skipped. */
    fun read(): List<JSONObject> = synchronized(fileLock) {
        flushNow()
        val lines = if (file == null) synchronized(pending) { ArrayList(pending) } else try {
            readLines()
        } catch (error: Throwable) {
            onError(error)
            emptyList()
        }
        lines.takeLast(max).mapNotNull { line -> try { JSONObject(line) } catch (_: Exception) { null } }
    }

    fun retain(keep: (JSONObject) -> Boolean) {
        synchronized(fileLock) {
            if (file == null) return
            try {
                val all = read()
                val kept = all.filter(keep)
                if (kept.size != all.size) rewrite(kept.map { it.toString() })
            } catch (error: Throwable) {
                onError(error)
            }
        }
    }

    fun clear() {
        synchronized(fileLock) {
            synchronized(pending) { pending.clear() }
            file?.delete()
            stored = 0
        }
    }

    private fun readLines(): List<String> =
        if (file == null || !file.exists()) emptyList() else file.readLines().filter { it.isNotBlank() }

    private fun rewrite(lines: List<String>) {
        val target = file ?: return
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(lines.joinToString("") { "\n$it" })
        if (!temp.renameTo(target)) {
            target.delete()
            if (!temp.renameTo(target)) throw java.io.IOException("Could not replace $target")
        }
        stored = lines.size
    }
}

internal fun String.cut(max: Int): String = if (length > max) take(max) + "…" else this

internal fun JSONObject.time(): Long = parseIso(optString("timestamp", "")) ?: 0L

internal fun parseIso(value: String): Long? {
    for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
        try {
            return SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(value)?.time
        } catch (_: Exception) {
        }
    }
    return null
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

/** `2h 05m`, `3m 10s`, `12s`. */
internal fun formatDuration(ms: Long): String {
    val seconds = maxOf(1L, ms / 1000)
    val minutes = seconds / 60
    val hours = minutes / 60
    return when {
        hours > 0 -> "%dh %02dm".format(Locale.US, hours, minutes % 60)
        minutes > 0 -> "%dm %02ds".format(Locale.US, minutes, seconds % 60)
        else -> "${seconds}s"
    }
}
