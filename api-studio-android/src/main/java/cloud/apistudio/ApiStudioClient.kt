package cloud.apistudio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal const val MAX_BREADCRUMBS = 100
internal const val MAX_BREADCRUMB_MESSAGE = 300
internal const val MAX_STACK_CHARS = 60_000
internal const val MAX_MESSAGE_CHARS = 4_000
internal const val LOG_BATCH = 50
internal const val ERROR_BATCH = 20

/** Shorter wait once a failed call is queued: what tends to come right before a crash. */
internal const val FAILURE_FLUSH_MS = 2_000L

/** A trail entry attached to every error event (the last 100 are kept, oldest first). */
public data class Breadcrumb @JvmOverloads constructor(
    /** `http`, `navigation`, `log`, `user`, or your own. */
    val category: String,
    val message: String? = null,
    /** `debug`, `info`, `warning`, or `error`. */
    val level: String? = null,
    val data: Map<String, Any?>? = null,
    /** ISO 8601; defaults to now. */
    val timestamp: String? = null,
) {
    internal fun toJson(): JSONObject = JSONObject()
        .put("timestamp", timestamp ?: isoNow())
        .put("category", category)
        .putIfNotNull("message", message)
        .putIfNotNull("level", level)
        .putIfNotNull("data", data)
}

/** One finished HTTP request, as an instrumentation saw it. */
internal class RecordedRequest(
    val method: String,
    val url: String,
    val startedAtMs: Long,
    val durationMs: Long,
    val requestHeaders: Map<String, String>? = null,
    val requestBody: CapturedBody = CapturedBody.NONE,
    val statusCode: Int = 0,
    val responseHeaders: Map<String, String>? = null,
    val responseBody: CapturedBody = CapturedBody.NONE,
    val error: String? = null,
    val cancelled: Boolean = false,
)

/**
 * The SDK engine: context, breadcrumbs, the persistent queues (logs, errors, analytics) and their uploaders.
 * Apps use [ApiStudio]; this class has no Android dependencies so it can be unit tested on the JVM.
 * Every public method swallows its own errors: the SDK never crashes or blocks the host app.
 */
public class ApiStudioClient internal constructor(
    private val apiKey: String,
    internal val options: ApiStudioOptions,
    /** Where queues, crashes and the install id live; null keeps everything in memory. */
    storageDir: File?,
    private val sdk: Map<String, String>,
    private val deviceProvider: () -> Map<String, Any?>,
    transport: Transport = HttpUrlConnectionTransport(),
    private val executor: ScheduledExecutorService = newExecutor(),
    private val logger: (String) -> Unit = {},
    connectivityFactory: (ActivityTrail) -> ConnectivityTracker? = { ConnectivityTracker(it) },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    public val sessionId: String = UUID.randomUUID().toString()
    internal val baseUrl: String = options.baseUrl.trimEnd('/')
    internal val redactor = Redactor(options.redactHeaders, options.redactKeys, options.includeDefaultRedaction)
    @Volatile private var user: UserInfo? = options.user
    @Volatile private var app: AppInfo? = options.app
    @Volatile private var installId: String? = null
    private val installIdFile = storageDir?.let { File(it, "install_id") }
    private val device: Map<String, Any?> by lazy {
        try {
            deviceProvider()
        } catch (_: Throwable) {
            emptyMap() // A missing system API must never break logging.
        }
    }
    private val breadcrumbs = ArrayDeque<JSONObject>()
    internal val logQueue = PersistentQueue(storageDir?.let { File(it, "logs.json") }, options.maxQueueSize, executor, ::onStorageError)
    internal val errorQueue = PersistentQueue(storageDir?.let { File(it, "errors.json") }, options.maxQueueSize, executor, ::onStorageError)
    internal val crashStore: CrashStore? = storageDir?.let { CrashStore(File(it, "crashes"), ::onStorageError) }
    /** The on-device activity trail, when `options.activityTrail` is set. */
    internal val trail: ActivityTrail? = options.activityTrail?.takeIf { options.enabled }
        ?.let { ActivityTrail(it, sessionId, redactor, storageDir, executor, ::onStorageError) }
    internal val connectivity: ConnectivityTracker? = trail?.takeIf { it.options.trackConnectivity }?.let { connectivityFactory(it) }

    /** False without an API key: nothing is queued for upload or sent. */
    private val uploads = apiKey.isNotBlank()
    private val logUploader = Uploader(
        "$baseUrl/api/v1/logs/batch", apiKey, transport, logQueue, "logs", LOG_BATCH, ::shrinkLog, ::debug,
    )
    private val errorUploader = Uploader(
        "$baseUrl/api/v1/errors/batch", apiKey, transport, errorQueue, "events", ERROR_BATCH, ::shrinkError, ::debug,
    )
    internal val analyticsQueue = PersistentQueue(
        storageDir?.let { File(it, "analytics.json") }, ANALYTICS_MAX_QUEUE, executor, ::onStorageError,
    )
    internal val analytics = AnalyticsState(clock)
    /** App analytics go only with an API key, and can be turned off with `options.analytics`. */
    private val analyticsOn: Boolean get() = uploads && enabled && options.analytics
    private val analyticsUploader = Uploader(
        "$baseUrl/api/v1/analytics/events", apiKey, transport, analyticsQueue, "events", ANALYTICS_BATCH, { null }, ::debug, clock,
    )
    @Volatile private var lastAnalyticsFlush = 0L
    @Volatile private var timer: ScheduledFuture<*>? = null
    private val failureFlushPending = java.util.concurrent.atomic.AtomicBoolean(false)

    public val enabled: Boolean get() = options.enabled

    /** Loads what the last launch left (queues, crashes, install id) and starts sending. */
    internal fun start() {
        if (!enabled) return
        trail?.let {
            it.record("app", "App started", data = app?.let { a -> mapOf("version" to a.version, "build" to a.build).filterValues { v -> v != null } })
            runInBackground(it::prune)
        }
        if (!uploads) {
            runInBackground(::loadInstallId)
            return
        }
        if (analyticsOn) startSession()
        runInBackground {
            loadInstallId()
            recoverCrashes()
            flushNow(force = false)
        }
        timer = try {
            executor.scheduleWithFixedDelay(
                { flushNow(force = false) },
                options.flushIntervalMs, options.flushIntervalMs, TimeUnit.MILLISECONDS,
            )
        } catch (error: Throwable) {
            debug("Could not schedule uploads: $error")
            null
        }
    }

    /** Stops the timer and sends what is queued. Blocks; for tests and shutdown. */
    internal fun close() {
        connectivity?.stop()
        timer?.cancel(false)
        timer = null
        try {
            executor.submit { flushNow(force = true) }.get(30, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        }
        executor.shutdown()
    }

    /** Stops this client without blocking: queued work (a last flush included) finishes in the background. */
    internal fun shutdownAsync() {
        connectivity?.stop()
        timer?.cancel(false)
        timer = null
        runInBackground { flushNow(force = true) }
        executor.shutdown()
    }

    // ---- context --------------------------------------------------------

    public fun setUser(user: UserInfo?) {
        this.user = user
    }

    public fun setApp(app: AppInfo) {
        this.app = this.app?.merge(app) ?: app
    }

    internal fun deviceJson(): JSONObject {
        val json = JSONObject()
        for ((key, value) in device) json.putIfNotNull(key, value)
        installId?.let { json.put("install_id", it) }
        return json
    }

    private fun putContext(json: JSONObject): JSONObject {
        json.put("session_id", sessionId)
        json.put("device", deviceJson())
        app?.let { json.put("app", it.toJson()) }
        user?.let { json.put("user", it.toJson()) }
        json.put("sdk", toJsonValue(sdk))
        return json
    }

    // ---- analytics ------------------------------------------------------

    /** Records one of the app's own events for the portal's Analytics page. */
    @JvmOverloads
    public fun trackEvent(name: String, parameters: Map<String, Any?>? = null) {
        if (!analyticsOn) return
        try {
            queueAnalytics(analytics.event(name, installId, parameters) ?: return)
        } catch (error: Throwable) {
            debug("Could not record an event: $error")
        }
    }

    /** Records a `screen_view`; a repeat of the screen already on top is ignored. */
    @JvmOverloads
    public fun trackScreen(name: String, parameters: Map<String, Any?>? = null) {
        if (!analyticsOn) return
        try {
            analytics.enterScreen(name) ?: return
            queueAnalytics(analytics.event("screen_view", installId, parameters) ?: return)
        } catch (error: Throwable) {
            debug("Could not record a screen: $error")
        }
    }

    private fun startSession() {
        analytics.newSession()
        val app = app
        trackEvent(
            "session_start",
            linkedMapOf(
                "platform" to "android",
                "os_version" to device["os_version"],
                "app_version" to app?.version,
                "app_build" to app?.build,
                "sdk" to "android",
                "sdk_version" to sdk["version"],
            ).filterValues { it != null },
        )
    }

    /**
     * Queues on the SDK thread: the install id (the anonymous user) is read from disk there first,
     * so events recorded right after launch still carry it.
     */
    private fun queueAnalytics(event: JSONObject) {
        runInBackground {
            if (!event.has("anonymous_user_id")) {
                if (installId == null) loadInstallId()
                event.putIfNotNull("anonymous_user_id", installId)
            }
            analyticsQueue.push(event)
            if (timer != null && analyticsQueue.size >= ANALYTICS_BATCH) flushAnalytics(force = false)
        }
    }

    private fun flushAnalytics(force: Boolean) {
        if (!analyticsOn) return
        lastAnalyticsFlush = clock()
        analyticsUploader.flush(force)
    }

    // ---- network --------------------------------------------------------

    /** False for API Studio's own uploads and for ignored URLs. */
    public fun shouldCapture(url: String): Boolean {
        if (!enabled || !options.captureNetwork || url.isEmpty()) return false
        if (url.startsWith(baseUrl)) return false
        if (options.ignoreUrls.any { url.contains(it) }) return false
        return options.ignoreUrlPatterns.none { it.containsMatchIn(url) }
    }

    internal fun recordRequest(input: RecordedRequest) {
        if (!shouldCapture(input.url)) return
        try {
            val statusCode = input.statusCode
            val failed = input.error != null || input.cancelled || statusCode == 0 || statusCode >= 400
            val log = JSONObject()
                .put("method", input.method.ifEmpty { "GET" }.uppercase())
                .put("url", redactor.redactUrl(input.url))
                .put("status_code", statusCode)
                .put("duration_ms", maxOf(0L, input.durationMs))
                .put("status", if (input.cancelled) "cancelled" else if (failed) "error" else "success")
                .putIfNotNull("query_params", redactor.redactQuery(parseQuery(input.url)))
                .put("request", payload(input.requestHeaders, input.requestBody))
                .put("response", payload(input.responseHeaders, input.responseBody))
                .putIfNotNull("error", input.error)
                .put("is_truncated", input.requestBody.truncated || input.responseBody.truncated)
                .put("timestamp", iso(input.startedAtMs))
            putContext(log)
            addHttpBreadcrumb(log)
            val processed = options.beforeSendLog?.let { it.process(log) ?: return } ?: log
            trail?.apiCall(processed)
            connectivity?.onApiCall(input.url, statusCode, input.cancelled, input.startedAtMs)
            if (!uploads) return
            logQueue.push(processed)
            onLogQueued(failed)
        } catch (error: Throwable) {
            debug("Could not record a request: $error")
        }
    }

    private fun payload(headers: Map<String, String>?, body: CapturedBody): JSONObject {
        val json = JSONObject()
        redactor.redactHeaders(headers)?.let { json.put("headers", toJsonValue(it)) }
        json.put("body", redactor.redactBody(body.body) ?: JSONObject.NULL)
        json.put("size_bytes", body.sizeBytes ?: JSONObject.NULL)
        return json
    }

    private fun addHttpBreadcrumb(log: JSONObject) {
        val path = log.getString("url").substringBefore('?')
        val statusCode = log.getInt("status_code")
        val error = log.optString("error", "")
        val data = linkedMapOf<String, Any?>(
            "method" to log.getString("method"),
            "url" to path,
            "status_code" to statusCode,
            "duration_ms" to log.getLong("duration_ms"),
        )
        if (error.isNotEmpty()) data["error"] = error.take(200)
        addBreadcrumb(
            Breadcrumb(
                category = "http",
                message = "${log.getString("method")} $path ${if (statusCode == 0) "failed" else statusCode.toString()}",
                level = if (log.getString("status") == "success") "info" else "error",
                data = data,
                timestamp = log.getString("timestamp"),
            ),
        )
    }

    // ---- errors ---------------------------------------------------------

    public fun addBreadcrumb(breadcrumb: Breadcrumb) {
        if (!enabled) return
        try {
            val message = breadcrumb.message
            val crumb = if (message != null && message.length > MAX_BREADCRUMB_MESSAGE) {
                breadcrumb.copy(message = message.take(MAX_BREADCRUMB_MESSAGE) + "…")
            } else breadcrumb
            val json = crumb.toJson()
            synchronized(breadcrumbs) {
                breadcrumbs.addLast(json)
                while (breadcrumbs.size > MAX_BREADCRUMBS) breadcrumbs.removeFirst()
            }
            addToTrail(crumb)
        } catch (error: Throwable) {
            debug("Could not add a breadcrumb: $error")
        }
    }

    /** API calls go to the trail from [recordRequest], after `beforeSendLog`. */
    private fun addToTrail(crumb: Breadcrumb) {
        val trail = trail ?: return
        if (crumb.category == "http") return
        val to = crumb.data?.get("to") as? String ?: crumb.message?.substringAfterLast("→ ")?.trim()
        if (crumb.category == "navigation" && to != null) trail.screen(to, crumb.timestamp)
        else trail.record(crumb.category, crumb.message ?: crumb.category, crumb.level, crumb.data, crumb.timestamp)
    }

    /**
     * The report's content, without the PDF. Reads files and may wait 3 s for
     * [ActivityTrailOptions.reportContext]: not for the main thread.
     */
    internal fun buildReport(reportOptions: ReportOptions, now: Long = System.currentTimeMillis()): ReportContent {
        val trail = checkNotNull(trail) { "API Studio: set options.activityTrail in init to build problem reports." }
        val context = putContext(JSONObject())
        connectivity?.let { context.getJSONObject("device").putIfNotNull("connection", connectionType()).putIfNotNull("internet", it.state) }
        val custom = reportContext(trail) + reportOptions.extra
        if (custom.isNotEmpty()) context.put("custom", toJsonValue(redactor.redactBody(custom)))
        return ReportBuilder(trail.readEntries(), trail.readCalls(), context, reportOptions, now).build()
    }

    private fun reportContext(trail: ActivityTrail): Map<String, Any?> {
        val provider = trail.options.reportContext ?: return emptyMap()
        val task = java.util.concurrent.FutureTask { provider.collect() }
        Thread(task, "ApiStudio-context").apply { isDaemon = true }.start()
        return try {
            task.get(3, TimeUnit.SECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            mapOf("report_context_error" to "took longer than 3 seconds")
        } catch (error: Throwable) {
            mapOf("report_context_error" to (error.cause ?: error).toString())
        }
    }

    internal fun breadcrumbsJson(): JSONArray = synchronized(breadcrumbs) { JSONArray(breadcrumbs.toList()) }

    @JvmOverloads
    public fun captureException(
        throwable: Throwable,
        tags: Map<String, String> = emptyMap(),
        extra: Map<String, Any?> = emptyMap(),
        fingerprint: List<String>? = null,
    ) {
        if (!enabled) return
        try {
            buildErrorEvent(throwable, fatal = false, handled = true, tags, extra, fingerprint)?.let {
                trail?.crash(it)
                if (!uploads) return
                errorQueue.push(it)
                // Send it now with the API calls that led to it; both queues stay on disk if the
                // app dies first, and go on the next launch.
                if (timer != null) runInBackground { flushNow(force = false) }
            }
        } catch (error: Throwable) {
            debug("Could not capture an error: $error")
        }
    }

    @JvmOverloads
    public fun captureMessage(message: String, tags: Map<String, String> = emptyMap(), extra: Map<String, Any?> = emptyMap()) {
        if (!enabled) return
        try {
            buildEvent("Message", message, null, fatal = false, handled = true, tags, extra, null)?.let {
                trail?.crash(it)
                if (uploads) errorQueue.push(it)
            }
        } catch (error: Throwable) {
            debug("Could not capture a message: $error")
        }
    }

    internal fun buildErrorEvent(
        throwable: Throwable,
        fatal: Boolean,
        handled: Boolean,
        tags: Map<String, String> = emptyMap(),
        extra: Map<String, Any?> = emptyMap(),
        fingerprint: List<String>? = null,
    ): JSONObject? {
        val titled = titleThrowable(throwable)
        return buildEvent(titled.javaClass.name, titled.message, stackTraceOf(throwable), fatal, handled, tags, extra, fingerprint)
    }

    private fun buildEvent(
        type: String,
        message: String?,
        stack: String?,
        fatal: Boolean,
        handled: Boolean,
        tags: Map<String, String>,
        extra: Map<String, Any?>,
        fingerprint: List<String>?,
    ): JSONObject? {
        val event = JSONObject()
            .put("exception_type", type.take(200))
            .putIfNotNull("message", message?.take(MAX_MESSAGE_CHARS))
            .putIfNotNull("stack_trace", stack?.take(MAX_STACK_CHARS))
            .put("fatal", fatal)
            .put("handled", handled)
            .put("timestamp", isoNow())
            .put("breadcrumbs", breadcrumbsJson())
        if (!fingerprint.isNullOrEmpty()) event.put("fingerprint", toJsonValue(fingerprint))
        if (tags.isNotEmpty()) event.put("tags", toJsonValue(tags))
        if (extra.isNotEmpty()) event.put("extra", toJsonValue(redactor.redactBody(extra)))
        putContext(event)
        val hook = options.beforeSendError ?: return event
        return hook.process(event)
    }

    /**
     * Called from the uncaught exception handler on the crashing thread. Writes the crash to disk
     * synchronously and never touches the network; it is sent on the next launch.
     */
    internal fun recordCrash(thread: Thread, throwable: Throwable) {
        if (!enabled) return
        val event = try {
            buildErrorEvent(throwable, fatal = true, handled = false, tags = mapOf("thread" to thread.name))
        } catch (_: Throwable) {
            null
        } ?: return
        if (uploads) {
            val store = crashStore
            if (store == null) errorQueue.push(event) else store.write(event)
            logQueue.persistNow()
        }
        trail?.crash(event)
        trail?.flushNow()
        if (analyticsOn) analyticsQueue.persistNow()
    }

    /** Moves crashes saved by an earlier launch into the error queue. */
    internal fun recoverCrashes() {
        val store = crashStore ?: return
        try {
            val pending = store.pending()
            if (pending.isEmpty()) return
            errorQueue.pushAll(pending.map { it.second })
            errorQueue.persistNow() // Saved in the queue before the crash files go.
            store.delete(pending.map { it.first })
            debug("Queued ${pending.size} crash(es) from the last launch.")
        } catch (error: Throwable) {
            debug("Could not recover crashes: $error")
        }
    }

    // ---- delivery -------------------------------------------------------

    /** Sends everything queued now, in the background. Errors go first. */
    public fun flush() {
        if (!uploads) return
        runInBackground { flushNow(force = true) }
    }

    /**
     * Logs normally wait for the next timer tick and go together. A full batch goes at once, and
     * a failed call pulls the next send in to [FAILURE_FLUSH_MS].
     */
    private fun onLogQueued(failed: Boolean) {
        if (timer == null) return // not started (or stopped): nothing sends
        if (logQueue.size >= LOG_BATCH) {
            runInBackground { logUploader.flush() }
            return
        }
        if (!failed || !failureFlushPending.compareAndSet(false, true)) return
        try {
            executor.schedule(
                {
                    failureFlushPending.set(false)
                    flushNow(force = false)
                },
                minOf(FAILURE_FLUSH_MS, options.flushIntervalMs), TimeUnit.MILLISECONDS,
            )
        } catch (error: Throwable) {
            failureFlushPending.set(false)
            debug("Could not schedule an upload: $error")
        }
    }

    /** The app left the foreground: save both queues and send them, the OS may kill it any time. */
    internal fun onBackground() {
        trail?.let {
            it.record("app", "App paused")
            runInBackground(it::flushNow)
        }
        connectivity?.onBackground()
        analytics.onBackground()
        if (!enabled || timer == null) return
        runInBackground {
            logQueue.persistNow()
            errorQueue.persistNow()
            analyticsQueue.persistNow()
            flushNow(force = true)
        }
    }

    /** The app came to the front, also right after it started. */
    internal fun onForeground() {
        trail?.record("app", "App resumed")
        connectivity?.onForeground()
        if (analytics.onForeground() && analyticsOn) startSession()
    }

    /** Sends on the calling thread. */
    internal fun flushNow(force: Boolean) {
        if (!uploads) return
        try {
            errorUploader.flush(force)
            logUploader.flush(force)
            if (force || clock() - lastAnalyticsFlush >= ANALYTICS_FLUSH_MS || analyticsQueue.size >= ANALYTICS_BATCH) {
                flushAnalytics(force)
            }
        } catch (error: Throwable) {
            debug("Flush failed: $error")
        }
    }

    private fun runInBackground(task: () -> Unit) {
        try {
            executor.execute {
                try {
                    task()
                } catch (error: Throwable) {
                    debug("Background task failed: $error")
                }
            }
        } catch (error: Throwable) {
            debug("Could not schedule work: $error")
        }
    }

    private fun loadInstallId() {
        val file = installIdFile
        installId = try {
            file?.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                ?: UUID.randomUUID().toString().also { id ->
                    file?.let {
                        it.parentFile?.mkdirs()
                        it.writeText(id)
                    }
                }
        } catch (_: Throwable) {
            installId ?: UUID.randomUUID().toString()
        }
    }

    private fun onStorageError(error: Throwable) = debug("Storage error: $error")

    internal fun debug(message: String) {
        if (options.debug) logger(message)
    }

    internal companion object {
        fun newExecutor(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "ApiStudio").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}

/**
 * The exception an issue is titled after. Android wraps exceptions thrown in lifecycle callbacks in a
 * plain RuntimeException ("Unable to start activity …") thrown from android.app; that wrapper would
 * give every such crash the same title, so the cause is used instead. The full trace is still sent.
 */
internal fun titleThrowable(throwable: Throwable): Throwable {
    var current = throwable
    repeat(5) {
        val cause = current.cause ?: return current
        val thrownByFramework = current.stackTrace.firstOrNull()?.className?.startsWith("android.app.") == true
        if (current.javaClass != RuntimeException::class.java || !thrownByFramework) return current
        current = cause
    }
    return current
}

/** Java's printed format (`at pkg.Class.method(File.kt:42)`, `Caused by: …`), which the backend parses. */
internal fun stackTraceOf(throwable: Throwable): String {
    val writer = StringWriter()
    PrintWriter(writer).use { throwable.printStackTrace(it) }
    return writer.toString()
}

internal fun shrinkLog(log: JSONObject): JSONObject? {
    val request = log.optJSONObject("request")
    val response = log.optJSONObject("response")
    val hasBody = { payload: JSONObject? -> payload != null && !payload.isNull("body") }
    if (!hasBody(request) && !hasBody(response)) return null
    val smaller = log.copy()
    smaller.optJSONObject("request")?.put("body", JSONObject.NULL)
    smaller.optJSONObject("response")?.put("body", JSONObject.NULL)
    smaller.put("is_truncated", true)
    return smaller
}

internal fun shrinkError(event: JSONObject): JSONObject? {
    val crumbs = event.optJSONArray("breadcrumbs")
    if (!event.has("extra") && (crumbs == null || isShrunk(crumbs))) return null
    val smaller = event.copy()
    smaller.remove("extra")
    if (crumbs != null) {
        val kept = JSONArray()
        for (i in maxOf(0, crumbs.length() - 10) until crumbs.length()) {
            val crumb = crumbs.optJSONObject(i)?.copy() ?: continue
            crumb.remove("data")
            kept.put(crumb)
        }
        smaller.put("breadcrumbs", kept)
    }
    return smaller
}

/** True once breadcrumbs are already cut to the last 10 without data, so shrinking ends. */
private fun isShrunk(crumbs: JSONArray): Boolean {
    if (crumbs.length() > 10) return false
    for (i in 0 until crumbs.length()) if (crumbs.optJSONObject(i)?.has("data") == true) return false
    return true
}

internal fun iso(epochMs: Long): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(epochMs))

internal fun isoNow(): String = iso(System.currentTimeMillis())
