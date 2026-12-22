package chat.convert.backend

import org.slf4j.LoggerFactory
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlin.concurrent.thread

/**
 * UDP LAN discovery for Convert clients. A client broadcasts [REQUEST] and receives the node's
 * public base URL, display name and server id. This lets a fresh install find the nearest reachable
 * node on the local network without asking the user for an address.
 */
object LanDiscovery {
    const val PORT = 47811
    const val REQUEST = "CONVERT_DISCOVER_V1"
    private val log = LoggerFactory.getLogger("LanDiscovery")

    fun localIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    fun localBaseUrl(port: Int, fallback: String): String {
        val configured = fallback.trim().trimEnd('/')
        val host = runCatching { java.net.URI(configured).host }.getOrNull()
        if (configured.isNotEmpty() && host != null && host != "localhost" && host != "127.0.0.1") return configured
        val ip = localIpv4() ?: return configured.ifEmpty { "http://localhost:$port" }
        return "http://$ip:$port"
    }

    /** Starts a daemon responder; returns null when the port is already owned by another local node. */
    fun start(port: Int, baseUrl: String, name: String, serverId: String, discoveryPort: Int = PORT): AutoCloseable? = runCatching {
        val socket = DatagramSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(discoveryPort))
        }
        val advertised = localBaseUrl(port, baseUrl)
        val payload = """{"baseUrl":"$advertised","name":"${name.replace("\"", "")}","serverId":"$serverId"}""".toByteArray(Charsets.UTF_8)
        val worker = thread(isDaemon = true, name = "convert-lan-discovery") {
            try {
                val buffer = ByteArray(512)
                while (!socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                    if (text == REQUEST) {
                        socket.send(DatagramPacket(payload, payload.size, packet.address, packet.port))
                    }
                }
            } catch (e: Exception) {
                if (!socket.isClosed) log.debug("LAN discovery stopped: {}", e.message)
            }
        }
        log.info("LAN discovery listening on UDP {} -> {}", discoveryPort, advertised)
        AutoCloseable {
            runCatching { socket.close() }
            worker.interrupt()
        }
    }.onFailure { log.warn("LAN discovery unavailable on UDP {}: {}", discoveryPort, it.message) }.getOrNull()
}
