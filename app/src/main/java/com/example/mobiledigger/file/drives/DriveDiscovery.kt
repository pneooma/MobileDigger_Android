package com.example.mobiledigger.file.drives

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.example.mobiledigger.util.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A MobileDigger library server found on the network. */
data class FoundServer(val address: String, val needsPassword: Boolean)

/** A computer, NAS or router on this Wi-Fi that offers something the app can open. */
data class FoundDevice(
    val addresses: List<String>,
    val name: String? = null,
    val smb: Boolean = false,
    val smbId: String? = null,
    val server: FoundServer? = null,
    /** WebDAV base URL. */
    val webdav: String? = null,
    /** Announced itself over mDNS: that name is the one the machine prefers. */
    val announced: Boolean = false
) {
    val host: String get() = addresses.first()
    val title: String get() = name ?: host
    val useful: Boolean get() = smb || server != null || webdav != null

    /** Same machine seen twice (found two ways, or it has both cable and Wi-Fi). */
    fun sameAs(o: FoundDevice) = addresses.any { it in o.addresses } || (smbId != null && smbId == o.smbId)

    fun mergedWith(o: FoundDevice): FoundDevice {
        val (first, second) = if (!announced && o.announced) o to this else this to o
        return FoundDevice(
            // Two addresses on one machine: the lowest is usually the fixed one (routers hand out
            // changing addresses from higher up), so it's the one worth saving.
            addresses = (first.addresses + second.addresses).distinct().sortedBy { a ->
                a.split('.').fold(0L) { n, p -> n * 256 + (p.toLongOrNull() ?: 0L) }
            },
            name = first.name ?: second.name,
            smb = smb || o.smb,
            smbId = smbId ?: o.smbId,
            server = first.server ?: second.server,
            webdav = first.webdav ?: second.webdav,
            announced = announced || o.announced
        )
    }
}

data class ScanState(
    val devices: List<FoundDevice> = emptyList(),
    val scanning: Boolean = false,
    val progress: Float = 0f,
    /** False when the phone isn't on a local network (mobile data only). */
    val onNetwork: Boolean = true
)

/**
 * Looks for drives on the local network, three ways at once: names announced over mDNS/Bonjour,
 * a quick knock on every address of the subnet, and NetBIOS for Windows names.
 * Never sends any password: it only checks what kind of service answers.
 */
class DriveScanner(private val context: Context?) {
    private val _state = MutableStateFlow(ScanState())
    val state: StateFlow<ScanState> = _state.asStateFlow()

    /** One full scan (about 10 s). Cancel the coroutine to stop early. */
    suspend fun scan() {
        val mine = localAddresses()
        _state.value = ScanState(scanning = true, onNetwork = mine.isNotEmpty())
        if (mine.isEmpty()) { _state.update { it.copy(scanning = false) }; return }
        val pool = Executors.newFixedThreadPool(THREADS) { r -> Thread(r, "drive-scan").apply { isDaemon = true } }
            .asCoroutineDispatcher()
        try {
            coroutineScope {
                val mdns = launch { context?.let { listenMdns(it, pool) } }
                val targets = mine.flatMap { subnet(it) }.distinct() - mine.toSet()
                val done = AtomicInteger(0)
                val hosts = targets.map { ip ->
                    launch(pool) {
                        if (isActive) probe(ip)
                        _state.update { it.copy(progress = done.incrementAndGet().toFloat() / targets.size) }
                    }
                }
                hosts.forEach { it.join() }
                mdns.cancel()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CrashLogger.log("DriveScanner", "scan failed", e)
        } finally {
            pool.close()
            _state.update { it.copy(scanning = false, progress = 1f) }
        }
    }

    private fun found(d: FoundDevice) = _state.update { s -> s.copy(devices = merge(s.devices, d)) }

    /** Everything the app can use on one address. Blocking. */
    private fun probe(ip: String) {
        val smb = knock(ip, 445)
        val http = HTTP_PORTS.take(2).associateWith { knock(ip, it) }
        // Nobody home (no answer at all on any port): skip the slower checks.
        if (smb == Knock.SILENT && http.values.all { it == Knock.SILENT }) return
        val open = http.filterValues { it == Knock.OPEN }.keys +
            HTTP_PORTS.drop(2).filter { knock(ip, it) == Knock.OPEN }
        var d = FoundDevice(listOf(ip), smb = smb == Knock.OPEN)
        for (port in open) {
            if (d.server == null) findServer(ip, port)?.let { d = d.copy(server = it) }
            if (d.webdav == null && d.server?.address != "$ip:$port") findWebDav(ip, port)?.let { d = d.copy(webdav = it) }
        }
        if (!d.useful) return
        found(d)
        if (d.smb) {
            SmbShares.serverId(ip)?.let { d = d.copy(smbId = it, name = SmbShares.nameIn(it)); found(d) }
            if (d.name == null) NetBios.name(ip)?.let { found(d.copy(name = it)) }
        }
    }

    private enum class Knock { OPEN, CLOSED, SILENT }

    private fun knock(ip: String, port: Int): Knock = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), KNOCK_MS) }
        Knock.OPEN
    } catch (e: ConnectException) {
        // "refused" comes from a live machine; "no route / host down" doesn't.
        if ("refused" in (e.message ?: "").lowercase()) Knock.CLOSED else Knock.SILENT
    } catch (_: Exception) { Knock.SILENT }

    // ----- mDNS -----

    private suspend fun listenMdns(context: Context, pool: kotlinx.coroutines.CoroutineDispatcher) = coroutineScope {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return@coroutineScope
        val queue = kotlinx.coroutines.channels.Channel<NsdServiceInfo>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val listeners = MDNS_TYPES.map { type ->
            object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) { queue.trySend(info) }
                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, code: Int) {}
                override fun onStopDiscoveryFailed(t: String, code: Int) {}
            }.also { l -> runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l) } }
        }
        try {
            launch {
                // Android resolves one service at a time.
                for (info in queue) {
                    val r = kotlinx.coroutines.withTimeoutOrNull(4_000) { resolve(nsd, info) } ?: continue
                    @Suppress("DEPRECATION") val ip = (r.host as? Inet4Address)?.hostAddress
                    if (ip == null || r.port <= 0) continue
                    val name = r.serviceName
                    val type = info.serviceType
                    launch(pool) {
                        when {
                            "_smb." in type -> {
                                found(FoundDevice(listOf(ip), name, smb = true, announced = true))
                                SmbShares.serverId(ip)?.let { found(FoundDevice(listOf(ip), name, smb = true, smbId = it, announced = true)) }
                            }
                            else -> findWebDav(ip, r.port)?.let { found(FoundDevice(listOf(ip), name, webdav = it, announced = true)) }
                        }
                    }
                }
            }
            awaitCancellation()
        } finally {
            listeners.forEach { l -> runCatching { nsd.stopServiceDiscovery(l) } }
            queue.close()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? =
        kotlinx.coroutines.suspendCancellableCoroutine { c ->
            runCatching {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(r: NsdServiceInfo) { if (c.isActive) c.resumeWith(Result.success(r)) }
                    override fun onResolveFailed(r: NsdServiceInfo, code: Int) { if (c.isActive) c.resumeWith(Result.success(null)) }
                })
            }.onFailure { if (c.isActive) c.resumeWith(Result.success(null)) }
        }

    companion object {
        private const val THREADS = 96
        private const val KNOCK_MS = 900
        private val MDNS_TYPES = listOf("_smb._tcp", "_webdav._tcp")
        /** The first two are tried on every address, the rest only on machines that are there. */
        private val HTTP_PORTS = listOf(8080, 80, 5005, 8000, 8081, 5000)

        private val http by lazy {
            Http.client.newBuilder().followRedirects(false)
                .connectTimeout(2, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS).build()
        }

        fun merge(list: List<FoundDevice>, d: FoundDevice): List<FoundDevice> {
            val same = list.filter { it.sameAs(d) }
            if (same.isEmpty()) return (list + d).sortedWith(ORDER)
            val merged = same.drop(1).fold(same.first()) { a, b -> a.mergedWith(b) }.mergedWith(d)
            return (list - same.toSet() + merged).sortedWith(ORDER)
        }

        private val ORDER = compareBy<FoundDevice>({ it.server == null }, { it.name == null }, { it.title.lowercase() })

        /** Asks the library for its top folder, without a password. */
        fun findServer(ip: String, port: Int): FoundServer? = runCatching {
            http.newCall(Request.Builder().url("http://$ip:$port/library/list?path=").build()).execute().use { r ->
                when {
                    r.code == 401 && "library" in (r.header("WWW-Authenticate") ?: "").lowercase() -> FoundServer("$ip:$port", true)
                    r.code == 200 && "json" in (r.header("Content-Type") ?: "") &&
                        r.peekBody(64 * 1024).string().let { "\"dirs\"" in it } -> FoundServer("$ip:$port", false)
                    else -> null
                }
            }
        }.getOrNull()

        fun findWebDav(ip: String, port: Int): String? = runCatching {
            val url = "http://$ip:$port/"
            http.newCall(Request.Builder().url(url).method("OPTIONS", null).build()).execute().use { r ->
                val dav = r.header("DAV") != null
                // Synology's WebDAV port asks for a login before it says anything.
                val locked = port == 5005 && r.code == 401 && (r.header("WWW-Authenticate") ?: "").startsWith("Basic", true)
                if (dav || locked) url.trimEnd('/') else null
            }
        }.getOrNull()

        /** This phone's addresses on home-type networks (not mobile data, not a VPN). */
        fun localAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { n -> n.isUp && !n.isLoopback && !n.isPointToPoint && SKIP.none { n.name.startsWith(it) } }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }.distinct()
        }.getOrDefault(emptyList())
        private val SKIP = listOf("rmnet", "ccmni", "tun", "ppp", "dummy", "v4-", "ipsec", "pdp", "utun", "docker")

        /** The 254 neighbours of [ip] (its /24, which is what home routers hand out). */
        fun subnet(ip: String): List<String> = ip.substringBeforeLast('.').let { p -> (1..254).map { "$p.$it" } }
    }
}

/** NetBIOS node status: the name Windows PCs and many NAS boxes go by. */
internal object NetBios {
    fun name(ip: String): String? = runCatching {
        DatagramSocket().use { s ->
            s.soTimeout = 1_000
            val q = ByteArray(50)
            q[0] = 0x4D; q[1] = 0x44; q[5] = 1
            q[12] = 0x20; q[13] = 'C'.code.toByte(); q[14] = 'K'.code.toByte()
            for (i in 15..44) q[i] = 'A'.code.toByte()
            q[47] = 0x21; q[49] = 1
            s.send(DatagramPacket(q, q.size, InetAddress.getByName(ip), 137))
            val buf = ByteArray(1500)
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            parse(buf.copyOf(p.length))
        }
    }.getOrNull()

    /** First unique (not workgroup) name with suffix 00 = the machine itself. */
    fun parse(b: ByteArray): String? {
        if (b.size < 57) return null
        val n = b[56].toInt() and 0xFF
        for (i in 0 until n) {
            val at = 57 + i * 18
            if (at + 18 > b.size) return null
            val group = b[at + 16].toInt() and 0x80 != 0
            if (b[at + 15].toInt() == 0 && !group) {
                return String(b, at, 15, Charsets.ISO_8859_1).trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }
}
