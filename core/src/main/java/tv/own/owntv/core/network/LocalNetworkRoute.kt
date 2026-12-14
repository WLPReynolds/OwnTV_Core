package tv.own.owntv.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import javax.net.SocketFactory

/**
 * Slightly Good TV: reach a server on the home network while a VPN carries this app.
 *
 * A per-app VPN (Surfshark's Bypasser in "Route via VPN" mode, for one) sends every connection the app
 * makes into the tunnel, so a share at 192.168.x.x can't be reached. For a server whose address is on
 * the local network, this hands out sockets bound to the physical Wi-Fi or Ethernet network instead;
 * everything else (the provider's streams) stays on the VPN. Android allows the bind only when the VPN
 * permits bypassing it; when it doesn't, the connection fails as before and the log says why.
 */
class LocalNetworkRoute(context: Context) {
    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    /** A socket factory for [host] that avoids the VPN, or null when none is needed or possible. */
    fun socketFactoryFor(host: String): SocketFactory? {
        if (!isLocalHost(host)) return null
        val manager = connectivity ?: return null
        val active = manager.activeNetwork ?: return null
        val activeCaps = manager.getNetworkCapabilities(active) ?: return null
        if (!activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val physical = physicalNetwork(manager) ?: run {
            android.util.Log.w(TAG, "VPN active but no Wi-Fi/Ethernet network to reach $host")
            return null
        }
        android.util.Log.i(TAG, "reaching $host over the local network, not the VPN")
        return Reporting(physical)
    }

    @Suppress("DEPRECATION") // allNetworks: still the plain way to see networks other than the default
    private fun physicalNetwork(manager: ConnectivityManager): Network? = manager.allNetworks.firstOrNull { n ->
        val caps = manager.getNetworkCapabilities(n) ?: return@firstOrNull false
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }

    /** The network's own factory, with a clear log line when the VPN refuses the bypass. */
    private class Reporting(private val network: Network) : SocketFactory() {
        private val inner = network.socketFactory
        private inline fun <T> report(block: () -> T): T = try {
            block()
        } catch (e: SocketException) {
            android.util.Log.w(TAG, "local route refused (the VPN may not allow bypassing it): ${e.message}")
            throw e
        }
        override fun createSocket(): Socket = report { inner.createSocket() }
        override fun createSocket(host: String, port: Int): Socket = report { inner.createSocket(host, port) }
        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            report { inner.createSocket(host, port, localHost, localPort) }
        override fun createSocket(host: InetAddress, port: Int): Socket = report { inner.createSocket(host, port) }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            report { inner.createSocket(address, port, localAddress, localPort) }
    }

    companion object {
        private const val TAG = "LanRoute"

        /**
         * True for a private or link-local IP literal (10/8, 172.16/12, 192.168/16, 169.254/16, IPv6
         * fc00::/7 and fe80::/10) and for names that only resolve at home: one label ("imac") or
         * ending .local, .lan or .home. A public name is left to the normal route.
         */
        fun isLocalHost(host: String): Boolean {
            val h = host.trim().trimStart('[').trimEnd(']').lowercase()
            if (h.isEmpty()) return false
            val v4 = h.split('.').takeIf { it.size == 4 }?.map { it.toIntOrNull() }
            if (v4 != null && v4.all { it != null && it in 0..255 }) {
                val (a, b) = v4[0]!! to v4[1]!!
                return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
            }
            if (':' in h) return h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe8") ||
                h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")
            if ('.' !in h) return true
            return h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home")
        }
    }
}
