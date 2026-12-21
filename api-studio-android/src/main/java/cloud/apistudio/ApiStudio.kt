package cloud.apistudio

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.io.File

/**
 * API Studio for Android: API logs, crashes and errors, and app analytics.
 *
 * ```
 * class App : Application() {
 *     override fun onCreate() {
 *         super.onCreate()
 *         ApiStudio.init(this, "YOUR_API_KEY")
 *     }
 * }
 * ```
 *
 * Every method is safe to call before [init] (it does nothing) and never throws.
 */
public object ApiStudio {
    internal const val SDK_NAME = "api_studio.android"
    internal const val PLATFORM = "android"
    private const val TAG = "ApiStudio"

    @Volatile
    internal var client: ApiStudioClient? = null
        private set

    /** True once [init] has run with `enabled = true`. */
    @JvmStatic
    public val isInitialized: Boolean get() = client?.enabled == true

    /**
     * Starts the SDK. Call once, from `Application.onCreate`, as early as possible so the crash
     * handler is in place before anything else runs. A second call replaces the first configuration.
     */
    @JvmStatic
    @JvmOverloads
    public fun init(context: Context, apiKey: String, options: ApiStudioOptions = ApiStudioOptions()) {
        try {
            require(apiKey.isNotBlank() || options.activityTrail != null) { "API Studio: apiKey is required (or set options.activityTrail)." }
            val appContext = context.applicationContext ?: context
            val app = packageAppInfo(appContext).let { fromPackage -> options.app?.let(fromPackage::merge) ?: fromPackage }
            options.app = app
            val debug = options.debug
            val next = ApiStudioClient(
                apiKey = apiKey,
                options = options,
                storageDir = File(appContext.filesDir, "apistudio"),
                sdk = mapOf("name" to SDK_NAME, "version" to BuildConfig.SDK_VERSION, "platform" to PLATFORM),
                deviceProvider = ::androidDevice,
                logger = { message -> if (debug) Log.d(TAG, message) },
            )
            client?.let { old -> runCatching { old.shutdownAsync() } }
            client = next
            if (!options.enabled) return
            if (options.captureErrors) ApiStudioCrashHandler.install { client }
            next.start()
            watchForeground(appContext)
            next.debug("Started; session ${next.sessionId}.")
        } catch (error: IllegalArgumentException) {
            throw error
        } catch (error: Throwable) {
            Log.w(TAG, "API Studio could not start: $error")
        }
    }

    /**
     * Starts the SDK without an API key, for problem reports only. Needs
     * [ApiStudioOptions.activityTrail]. Nothing leaves the device until the user shares a report.
     */
    @JvmStatic
    public fun init(context: Context, options: ApiStudioOptions) {
        init(context, "", options)
    }

    @Volatile private var watchingForeground = false

    /**
     * Sends everything queued when the last activity stops (the app went to the background or is
     * closing): the OS may kill a background app at any time. Registered once; it always talks to
     * the current client.
     */
    private fun watchForeground(context: Context) {
        if (watchingForeground) return
        val application = context as? Application ?: return
        watchingForeground = true
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            private var changingConfiguration = false

            override fun onActivityStarted(activity: Activity) {
                if (started++ == 0 && !changingConfiguration) client?.onForeground()
                changingConfiguration = false
            }

            override fun onActivityStopped(activity: Activity) {
                started = maxOf(0, started - 1)
                if (started == 0) {
                    changingConfiguration = activity.isChangingConfigurations
                    if (!changingConfiguration) client?.onBackground()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {
                val current = client ?: return
                try {
                    val name = activity.javaClass.simpleName
                    current.trackScreen(name)
                    val trail = current.trail ?: return
                    if (trail.options.trackActivities) current.addBreadcrumb(navigation(name))
                    if (trail.options.trackTaps) activity.window?.let(TapTracker::install)
                } catch (_: Throwable) {
                    // Never break an activity.
                }
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** Attaches a user or tester to everything sent from now on. Pass null on sign-out. */
    @JvmStatic
    public fun setUser(user: UserInfo?) {
        client?.setUser(user)
    }

    /** Overrides fields of the app release (filled from the package by default). */
    @JvmStatic
    public fun setApp(app: AppInfo) {
        client?.setApp(app)
    }

    /** Reports a caught exception (`handled: true`, `fatal: false`). */
    @JvmStatic
    @JvmOverloads
    public fun captureException(
        throwable: Throwable,
        tags: Map<String, String> = emptyMap(),
        extra: Map<String, Any?> = emptyMap(),
        fingerprint: List<String>? = null,
    ) {
        client?.captureException(throwable, tags, extra, fingerprint)
    }

    /** Reports a message as an issue of type `Message`. */
    @JvmStatic
    @JvmOverloads
    public fun captureMessage(message: String, tags: Map<String, String> = emptyMap(), extra: Map<String, Any?> = emptyMap()) {
        client?.captureMessage(message, tags, extra)
    }

    @JvmStatic
    public fun addBreadcrumb(breadcrumb: Breadcrumb) {
        client?.addBreadcrumb(breadcrumb)
    }

    /** Shortcut for `addBreadcrumb(Breadcrumb(category, message))`. */
    @JvmStatic
    @JvmOverloads
    public fun addBreadcrumb(category: String, message: String, data: Map<String, Any?>? = null) {
        client?.addBreadcrumb(Breadcrumb(category, message, data = data))
    }

    /**
     * Records the screen the user is on, for the portal's Analytics page and the activity trail.
     * Activities are recorded for you; use it for fragments and Compose destinations. A repeat of
     * the screen already on top is ignored by analytics.
     */
    @JvmStatic
    @JvmOverloads
    public fun trackScreen(name: String, parameters: Map<String, Any?>? = null) {
        val current = client ?: return
        current.addBreadcrumb(navigation(name))
        current.trackScreen(name, parameters)
    }

    /**
     * Records one of your app's own events for the portal's Analytics page, e.g.
     * `ApiStudio.trackEvent("purchase", mapOf("plan" to "pro"))`. Names are cut at 100 characters;
     * [parameters] keep the first 25 keys, with numbers, booleans and strings (cut at 500
     * characters). Do not put personal data in them. Needs an API key.
     */
    @JvmStatic
    @JvmOverloads
    public fun trackEvent(name: String, parameters: Map<String, Any?>? = null) {
        client?.trackEvent(name, parameters)
    }

    private fun navigation(name: String) = Breadcrumb("navigation", name, data = mapOf("to" to name))

    /** Records a tap, e.g. from Compose. Taps on views are recorded for you when the activity trail is on. */
    @JvmStatic
    public fun trackTap(label: String) {
        client?.addBreadcrumb(Breadcrumb("tap", "Tapped $label"))
    }

    /**
     * Asks the user what went wrong, then shares the problem report as one PDF through the share
     * sheet. Call it from a "Report a problem" button. Needs [ApiStudioOptions.activityTrail].
     */
    @JvmStatic
    public fun reportProblem(activity: Activity) {
        if (client?.trail == null) Log.w(TAG, "reportProblem needs options.activityTrail.") else ReportSharing.ask(activity)
    }

    /** Shares the problem report without asking anything, for when you have your own form. */
    @JvmStatic
    @JvmOverloads
    public fun shareSupportReport(activity: Activity, options: ReportOptions = ReportOptions()) {
        if (client?.trail == null) Log.w(TAG, "shareSupportReport needs options.activityTrail.") else ReportSharing.share(activity, options)
    }

    /**
     * Builds the problem report for your own upload. Call it off the main thread.
     * @throws IllegalStateException when the activity trail is off.
     */
    @JvmStatic
    @JvmOverloads
    public fun buildSupportReport(options: ReportOptions = ReportOptions()): SupportReport {
        val current = checkNotNull(client) { "API Studio: call init first." }
        val now = System.currentTimeMillis()
        val content = current.buildReport(options, now)
        return SupportReport(
            pdf = ReportPdf.render(content.blocks), text = content.text, json = content.json.toString(2), findings = content.findings,
            fileName = reportFileName(now), apiCalls = content.apiCalls, failedApiCalls = content.failedApiCalls, crashes = content.crashes,
        )
    }

    /** Deletes the activity trail, e.g. on sign-out. */
    @JvmStatic
    public fun clearActivityTrail() {
        client?.trail?.clear()
    }

    /** Sends everything queued now, in the background. */
    @JvmStatic
    public fun flush() {
        client?.flush()
    }

    private fun packageAppInfo(context: Context): AppInfo = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val build = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        AppInfo(
            name = context.applicationInfo.loadLabel(context.packageManager).toString(),
            version = info.versionName,
            build = build.toString(),
        )
    } catch (_: PackageManager.NameNotFoundException) {
        AppInfo()
    } catch (_: Throwable) {
        AppInfo()
    }
}

internal fun androidDevice(): Map<String, Any?> = linkedMapOf(
    "os" to "android",
    "os_version" to Build.VERSION.RELEASE,
    "api_level" to Build.VERSION.SDK_INT,
    "model" to Build.MODEL,
    "manufacturer" to Build.MANUFACTURER,
    "brand" to Build.BRAND,
    "abi" to Build.SUPPORTED_ABIS?.firstOrNull(),
    "is_emulator" to isEmulator(),
)

private fun isEmulator(): Boolean = try {
    Build.FINGERPRINT?.startsWith("generic") == true ||
        Build.FINGERPRINT?.contains("emulator") == true ||
        Build.MODEL?.contains("sdk_gphone") == true ||
        Build.PRODUCT?.contains("sdk") == true
} catch (_: Throwable) {
    false
}
