package ai.sillygirl.network

import ai.sillygirl.App
import ai.sillygirl.proxy.VpnConnectionState
import ai.sillygirl.proxy.VpnStatusStore
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttpClient factory so all subsystems (LLM clients, remote IM,
 * MCP, model/skill downloads) reuse a single ConnectionPool and Dispatcher
 * thread pool instead of spawning 15+ independent pools and thread executors.
 *
 * When the built-in DualProxyVpnService (mihomo) is connected, non-loopback
 * requests are explicitly routed through mihomo's local mixed-port (127.0.0.1:7890)
 * so in-app services like Telegram IM never suffer from IPv6 leaks or stale DNS caches.
 */
object HttpClientProvider {

    private const val LOCAL_PROXY_HOST = "127.0.0.1"
    private const val LOCAL_PROXY_PORT = 7890
    private const val STATUS_CACHE_TTL_MS = 1000L

    @Volatile
    private var cachedVpnConnected = false

    @Volatile
    private var cachedAtMs = 0L

    private val localMihomoProxy = Proxy(
        Proxy.Type.HTTP,
        InetSocketAddress(LOCAL_PROXY_HOST, LOCAL_PROXY_PORT),
    )

    private fun isLocalVpnConnected(): Boolean {
        val now = System.currentTimeMillis()
        if (now - cachedAtMs < STATUS_CACHE_TTL_MS) {
            return cachedVpnConnected
        }
        val ctx = App.appContext ?: return false
        val connected = runCatching {
            VpnStatusStore.read(ctx).state == VpnConnectionState.CONNECTED
        }.getOrDefault(false)
        cachedVpnConnected = connected
        cachedAtMs = now
        return connected
    }

    private fun isLoopbackHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase()
        return h == "localhost" || h == "127.0.0.1" || h == "::1" || h == "[::1]" || h.startsWith("127.")
    }

    private val dynamicProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            if (uri != null && isLoopbackHost(uri.host)) {
                return listOf(Proxy.NO_PROXY)
            }
            return if (isLocalVpnConnected()) {
                listOf(localMihomoProxy, Proxy.NO_PROXY)
            } else {
                listOf(Proxy.NO_PROXY)
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            // Force refresh on next request in case VPN just disconnected/reloaded
            cachedAtMs = 0L
        }
    }

    private val sharedLazy = lazy {
        OkHttpClient.Builder()
            .proxySelector(dynamicProxySelector)
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(30_000L, TimeUnit.MILLISECONDS)
            .readTimeout(60_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    val shared: OkHttpClient by sharedLazy

    fun newBuilder(): OkHttpClient.Builder = shared.newBuilder()

    /**
     * Drop idle pooled connections and invalidate cached VPN proxy state.
     * Call after network switches or when manually restarting a long-lived
     * IM channel so fresh sockets are opened instead of reusing stale/half-open ones.
     */
    fun resetConnections() {
        cachedAtMs = 0L
        if (sharedLazy.isInitialized()) {
            runCatching { shared.connectionPool.evictAll() }
        }
    }
}
