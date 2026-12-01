package com.example.mobiledigger.file.drives

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.NamedPipe
import com.hierynomus.smbj.share.PipeShare
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * Asks a computer which folders it shares: NetShareEnum over the srvsvc pipe (DCE/RPC), the same
 * call Windows Explorer makes. smbj has no RPC layer, and this is the only call needed.
 */
object SmbShares {
    private fun client(seconds: Long) = SMBClient(
        SmbConfig.builder()
            .withSecurityProvider(BCSecurityProvider())
            .withTimeout(seconds, TimeUnit.SECONDS)
            .withSoTimeout(seconds, TimeUnit.SECONDS)
            .withSocketFactory(TimeoutSocketFactory(5_000))
            .build()
    )

    /** Folder shares on [address], sorted. Empty [user] = guest. Throws a readable [DriveException]. */
    fun list(address: String, user: String, password: String, domain: String = ""): List<String> {
        val a = address.trim().removePrefix("smb://").substringBefore('/')
        val host = a.substringBefore(':')
        val port = a.substringAfter(':', "").toIntOrNull() ?: SMBClient.DEFAULT_PORT
        try {
            client(15).use { c ->
                c.connect(host, port).use { conn ->
                    val auth = if (user.isBlank()) AuthenticationContext.guest()
                    else AuthenticationContext(user.trim(), password.toCharArray(), domain.trim().ifBlank { null })
                    conn.authenticate(auth).use { session ->
                        (session.connectShare("IPC$") as PipeShare).use { ipc ->
                            ipc.open(
                                "srvsvc", SMB2ImpersonationLevel.Impersonation,
                                EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                                null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null
                            ).use { pipe -> return enumerate(pipe, host) }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            val ex = SmbErrors.explain(e, host, "IPC$")
            // As guest, every refusal (signing, no guest account, access denied…) means "log in".
            throw if (user.isBlank() && ex !is DriveUnreachableException) DriveAuthException("$host needs a username and password", e) else ex
        }
    }

    /** A computer's stable SMB id: tells apart two machines from one machine with two addresses. */
    fun serverId(host: String): String? = runCatching {
        client(4).use { c -> c.connect(host).use { it.connectionContext.serverGuid?.toString() } }
    }.getOrNull()

    /** Samba builds its id from the machine's name ("acer" + zeros); null when it's a real random id. */
    fun nameIn(serverId: String): String? = runCatching {
        val u = java.util.UUID.fromString(serverId)
        val m = u.mostSignificantBits
        // Windows GUID layout: the first three groups are little-endian.
        val bytes = le(16).putInt((m ushr 32).toInt()).putShort((m ushr 16).toShort()).putShort(m.toShort())
            .order(ByteOrder.BIG_ENDIAN).putLong(u.leastSignificantBits).array()
        val name = bytes.takeWhile { it.toInt() != 0 }
        val ok = name.size in 2..15 && bytes.drop(name.size).all { it.toInt() == 0 } &&
            name.all { it.toInt().toChar().let { c -> c.isLetterOrDigit() || c == '-' || c == '_' } && it > 0 }
        if (ok) String(name.toByteArray(), Charsets.US_ASCII).uppercase() else null
    }.getOrNull()

    private fun enumerate(pipe: NamedPipe, host: String): List<String> {
        val bound = exchange(pipe, bindPdu())
        if (bound[2].toInt() != 12) throw DriveException("$host won't list its shared folders. Type the share name instead.")
        val stub = exchange(pipe, requestPdu("\\\\$host")).let { it.copyOfRange(24, it.size) }
        return parse(stub)
    }

    /** Sends one PDU, returns the whole answer with later fragments' payloads appended. */
    private fun exchange(pipe: NamedPipe, pdu: ByteArray): ByteArray {
        var data = pipe.transact(pdu)
        val out = ByteArrayOutputStream()
        while (true) {
            while (data.size < 16 || data.size < fragLength(data)) {
                val buf = ByteArray(65536)
                val n = pipe.read(buf)
                if (n <= 0) throw DriveException("The computer's answer was cut short")
                data += buf.copyOf(n)
            }
            if (data[2].toInt() == 3 || data[2].toInt() == 13) throw DriveException("The computer refused to list its shared folders. Type the share name instead.")
            val len = fragLength(data)
            if (out.size() == 0) out.write(data, 0, len) else out.write(data, 24, len - 24)
            val last = data[3].toInt() and 0x02 != 0
            if (last) return out.toByteArray()
            data = data.copyOfRange(len, data.size)
        }
    }

    private fun fragLength(b: ByteArray) =
        ((b[8].toInt() and 0xFF) or ((b[9].toInt() and 0xFF) shl 8)).also { if (it < 24) throw DriveException("Unexpected answer from the computer") }

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun header(type: Int, length: Int, callId: Int): ByteBuffer =
        le(length).put(5).put(0).put(type.toByte()).put(3)
            .put(byteArrayOf(0x10, 0, 0, 0)).putShort(length.toShort()).putShort(0).putInt(callId)

    private fun bindPdu(): ByteArray = header(11, 72, 1)
        .putShort(4280).putShort(4280).putInt(0)                  // fragment sizes, association group
        .putInt(1).putShort(0).putShort(1)                        // one context, id 0, one transfer syntax
        .put(hex("c84f324b7016d30112785a47bf6ee188")).putInt(3)   // srvsvc 4b324fc8-1670-01d3-1278-5a47bf6ee188 v3.0
        .put(hex("045d888aeb1cc9119fe808002b104860")).putInt(2)   // NDR v2
        .array()

    private fun requestPdu(server: String): ByteArray {
        val name = (server + "\u0000").toByteArray(Charsets.UTF_16LE)
        val chars = name.size / 2
        val padded = (name.size + 3) / 4 * 4
        val stub = le(4 + 12 + padded + 4 + 4 + 4 + 8 + 4 + 8)
            .putInt(0x20000).putInt(chars).putInt(0).putInt(chars).put(name).apply { position(16 + padded) }
            .putInt(1).putInt(1).putInt(0x20004).putInt(0).putInt(0)  // level 1, empty container
            .putInt(-1)                                               // no size limit
            .putInt(0x20008).putInt(0)                                // resume handle
            .array()
        return header(0, 24 + stub.size, 2).putInt(stub.size).putShort(0).putShort(15).put(stub).array()
    }

    /** NetShareEnum level 1 answer → names of ordinary folder shares. */
    internal fun parse(stub: ByteArray): List<String> = try {
        val b = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
        b.int; b.int                                        // level, union tag
        if (b.int == 0) emptyList() else {
            val count = b.int
            if (count <= 0 || b.int == 0) emptyList() else {
                b.int                                       // array size
                require(count <= b.remaining() / 12)
                val heads = List(count) { Triple(b.int, b.int, b.int) } // name ptr, type, comment ptr
                fun str(): String {
                    b.int; b.int
                    val n = b.int
                    require(n in 0..b.remaining() / 2)
                    val raw = ByteArray(n * 2).also { b.get(it) }
                    while (b.position() % 4 != 0 && b.hasRemaining()) b.get()
                    return String(raw, Charsets.UTF_16LE).trimEnd('\u0000')
                }
                heads.mapNotNull { (name, type, comment) ->
                    val s = if (name != 0) str() else ""
                    if (comment != 0) str()
                    // Type 0 = disk; the high bit marks admin shares (C$, ADMIN$).
                    s.takeIf { type and 0xFFFF == 0 && type >= 0 && it.isNotBlank() && !it.endsWith("$") }
                }.sortedBy { it.lowercase() }
            }
        }
    } catch (e: RuntimeException) { throw DriveException("Couldn't read the list of shared folders. Type the share name instead.", e) }

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/** Plain sockets that give up connecting after [timeoutMs] (the default waits minutes for a dead address). */
internal class TimeoutSocketFactory(private val timeoutMs: Int) : javax.net.SocketFactory() {
    private fun open(addr: java.net.InetSocketAddress, local: java.net.InetSocketAddress? = null) = java.net.Socket().apply {
        try { local?.let { bind(it) }; connect(addr, timeoutMs) } catch (e: Exception) { runCatching { close() }; throw e }
    }
    override fun createSocket() = java.net.Socket()
    override fun createSocket(host: String, port: Int) = open(java.net.InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, l: java.net.InetAddress?, lp: Int) =
        open(java.net.InetSocketAddress(host, port), java.net.InetSocketAddress(l, lp))
    override fun createSocket(host: java.net.InetAddress, port: Int) = open(java.net.InetSocketAddress(host, port))
    override fun createSocket(host: java.net.InetAddress, port: Int, l: java.net.InetAddress?, lp: Int) =
        open(java.net.InetSocketAddress(host, port), java.net.InetSocketAddress(l, lp))
}
