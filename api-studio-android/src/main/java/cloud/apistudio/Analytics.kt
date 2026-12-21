package cloud.apistudio

import org.json.JSONObject
import java.util.UUID

/*
 * App analytics for the portal's Analytics page: users, sessions, screens and events.
 *
 * The same rules apply in every API Studio SDK (Flutter, Android, iOS, JavaScript), so the portal
 * counts them the same way:
 * - on whenever an API key is set; `options.analytics = false` turns it off;
 * - `session_start` on launch, and when the app comes back after 30 minutes or more in the background;
 * - `screen_view` for every screen change (activities automatically, the rest with `trackScreen`),
 *   ignoring a repeat of the screen already on top;
 * - the app's own events from `ApiStudio.trackEvent`;
 * - users are counted by the install id, a random id kept on the device;
 * - events wait up to 30 s and go in batches of 50 to `/api/v1/analytics/events`, and everything is
 *   sent when the app goes to the background.
 */

internal const val ANALYTICS_BATCH = 50
internal const val ANALYTICS_MAX_QUEUE = 1_000
internal const val ANALYTICS_FLUSH_MS = 30_000L
internal const val ANALYTICS_SESSION_TIMEOUT_MS = 30 * 60 * 1_000L
internal const val ANALYTICS_MAX_EVENT_NAME = 100
internal const val ANALYTICS_MAX_SCREEN_NAME = 200
internal const val ANALYTICS_MAX_PARAMETERS = 25
internal const val ANALYTICS_MAX_PARAMETER_KEY = 40
internal const val ANALYTICS_MAX_PARAMETER_VALUE = 500

/**
 * Keeps the first [ANALYTICS_MAX_PARAMETERS] keys; values that are numbers, booleans or null stay,
 * strings are cut at [ANALYTICS_MAX_PARAMETER_VALUE] and anything else becomes its string form.
 */
internal fun cleanAnalyticsParameters(input: Map<String, Any?>?): JSONObject {
    val out = JSONObject()
    if (input == null) return out
    for ((rawKey, value) in input) {
        if (out.length() >= ANALYTICS_MAX_PARAMETERS) break
        val key = rawKey.trim().take(ANALYTICS_MAX_PARAMETER_KEY)
        if (key.isEmpty()) continue
        out.put(
            key,
            when (value) {
                null -> JSONObject.NULL
                is Boolean, is Int, is Long -> value
                is Double -> if (value.isFinite()) value else JSONObject.NULL
                is Float -> if (value.isFinite()) value.toDouble() else JSONObject.NULL
                is Number -> value.toDouble().takeIf { it.isFinite() } ?: JSONObject.NULL
                is String -> value.take(ANALYTICS_MAX_PARAMETER_VALUE)
                else -> value.toString().take(ANALYTICS_MAX_PARAMETER_VALUE)
            },
        )
    }
    return out
}

/** Session, current screen and event building. Thread-safe. */
internal class AnalyticsState(private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile var sessionId: String? = null
        private set
    @Volatile var currentScreen: String? = null
        private set
    @Volatile private var backgroundedAt: Long = 0

    @Synchronized
    fun newSession(): String = UUID.randomUUID().toString().also { sessionId = it }

    @Synchronized
    fun onBackground() {
        if (backgroundedAt == 0L) backgroundedAt = clock()
    }

    /** True when a new session should start: back after [ANALYTICS_SESSION_TIMEOUT_MS] or more. */
    @Synchronized
    fun onForeground(): Boolean {
        val since = backgroundedAt
        backgroundedAt = 0
        return since != 0L && clock() - since >= ANALYTICS_SESSION_TIMEOUT_MS
    }

    /** The screen to record, or null for an empty name or a repeat of the screen on top. */
    @Synchronized
    fun enterScreen(name: String): String? {
        val clean = name.trim().take(ANALYTICS_MAX_SCREEN_NAME)
        if (clean.isEmpty() || clean == currentScreen) return null
        currentScreen = clean
        return clean
    }

    fun event(name: String, anonymousId: String?, parameters: Map<String, Any?>?): JSONObject? {
        val clean = name.trim().take(ANALYTICS_MAX_EVENT_NAME)
        if (clean.isEmpty()) return null
        return JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("event_name", clean)
            .putIfNotNull("screen_name", currentScreen)
            .putIfNotNull("anonymous_user_id", anonymousId)
            .putIfNotNull("session_id", sessionId)
            .put("timestamp", iso(clock()))
            .put("parameters", cleanAnalyticsParameters(parameters))
    }
}
