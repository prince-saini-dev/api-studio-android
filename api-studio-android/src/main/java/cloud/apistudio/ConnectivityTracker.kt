package cloud.apistudio

import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Notes in the trail when the internet was missing. It does not watch the network: it looks when an
 * API call got no response, when the app comes to the front, and, while offline in the foreground,
 * until the internet is back. All state is used on [executor] only.
 */
internal class ConnectivityTracker(
    private val trail: ActivityTrail,
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ApiStudio-network").apply { isDaemon = true }
    },
    private val connection: () -> String? = ::connectionType,
    private val reach: (List<Pair<String, Int>>) -> Boolean = ::canReachAny,
) {
    private var online: Boolean? = null
    private var lastOnlineAt = 0L
    private var offlineSince = 0L
    private var apiHost: Pair<String, Int>? = null
    private var foreground = true
    private var offlineChecks = 0
    private var lastWorkingNote = 0L
    private var next: ScheduledFuture<*>? = null

    /** `working`, `not working`, or null when not known. */
    @Volatile var state: String? = null
        private set

    fun onApiCall(url: String, statusCode: Int, cancelled: Boolean, startedAtMs: Long) = run {
        val uri = try { URI(url.substringBefore('?')) } catch (_: Exception) { null }
        uri?.host?.let { apiHost = it to (if (uri.port > 0) uri.port else if (uri.scheme == "http") 80 else 443) }
        when {
            cancelled -> {}
            statusCode != 0 && online == false -> check() // may come from the app's own cache
            statusCode != 0 -> { online = true; state = "working"; lastOnlineAt = System.currentTimeMillis() }
            online != false -> check(failedHost = uri?.host ?: "the server", failedAt = startedAtMs)
        }
    }

    fun onForeground() = run {
        foreground = true
        offlineChecks = 0
        if (online == false) check() else if (connection() == "none") setOffline(System.currentTimeMillis(), "none")
    }

    fun onBackground() = run {
        foreground = false
        next?.cancel(false)
    }

    fun stop() {
        executor.shutdownNow()
    }

    private fun run(task: () -> Unit) {
        try {
            executor.execute { try { task() } catch (_: Throwable) {} }
        } catch (_: Throwable) {
            // Stopped.
        }
    }

    private fun check(failedHost: String? = null, failedAt: Long? = null) {
        next?.cancel(false)
        val via = connection()
        val works = via != "none" && reach(listOfNotNull(apiHost, "cloudflare.com" to 443, "8.8.8.8" to 53))
        if (works) setOnline(via, failedHost) else setOffline(failedAt ?: System.currentTimeMillis(), via)
    }

    private fun setOffline(noticedAt: Long, via: String?) {
        if (online != false) {
            online = false
            state = "not working"
            offlineChecks = 0
            offlineSince = maxOf(noticedAt, lastOnlineAt) // not before the last call that got through
            trail.record(
                "network",
                if (via == null || via == "none") "No internet: the device had no network" else "No internet, although connected to $via",
                level = "warning", data = mapOf("online" to false, "connection" to via), timestamp = iso(offlineSince),
            )
        }
        if (!foreground) return
        val delay = OFFLINE_DELAYS_S[minOf(offlineChecks++, OFFLINE_DELAYS_S.size - 1)]
        next?.cancel(false)
        next = executor.schedule({ try { check() } catch (_: Throwable) {} }, delay, TimeUnit.SECONDS)
    }

    private fun setOnline(via: String?, failedHost: String?) {
        val wasOffline = online == false
        val now = System.currentTimeMillis()
        online = true
        state = "working"
        lastOnlineAt = now
        val suffix = if (via == null || via == "other") "" else " ($via)"
        if (wasOffline) {
            val away = now - offlineSince
            trail.record(
                "network", "Internet back$suffix after about ${formatDuration(away)}",
                data = mapOf("online" to true, "offline_ms" to away, "connection" to via),
            )
        } else if (failedHost != null && now - lastWorkingNote >= 60_000) {
            lastWorkingNote = now
            trail.record(
                "network", "Internet was working$suffix when the call to $failedHost got no response",
                data = mapOf("online" to true, "connection" to via),
            )
        }
    }

    private companion object {
        val OFFLINE_DELAYS_S = longArrayOf(10, 20, 30, 60)
    }
}

/** Whether any target accepts a connection within 5 s. Nothing is sent. */
internal fun canReachAny(targets: List<Pair<String, Int>>): Boolean {
    val reached = AtomicBoolean(false)
    val answered = CountDownLatch(1)
    val left = java.util.concurrent.atomic.AtomicInteger(targets.size)
    for ((host, port) in targets) {
        Thread({
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), 5000) }
                reached.set(true)
            } catch (_: Throwable) {
            }
            if (reached.get() || left.decrementAndGet() == 0) answered.countDown()
        }, "ApiStudio-probe").apply { isDaemon = true }.start()
    }
    answered.await(8, TimeUnit.SECONDS)
    return reached.get()
}

/** Read from the interface names: needs no permission and no traffic. Null when it cannot be told. */
internal fun connectionType(): String? = try {
    val names = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback && it.inetAddresses.toList().any { a -> !a.isLinkLocalAddress } }
        .map { it.name.lowercase() }
    fun has(vararg prefixes: String) = names.any { name -> prefixes.any(name::startsWith) }
    when {
        names.isEmpty() -> "none"
        has("wlan") -> "Wi-Fi" // mobile interfaces can stay up for calls while on Wi-Fi
        has("rmnet", "ccmni", "pdp", "wwan") -> "mobile data"
        has("eth") -> "ethernet"
        else -> "other"
    }
} catch (_: Throwable) {
    null
}
