package com.example.mobiledigger.file.drives

import android.util.Xml
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

internal object Http {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun encodeSegments(path: String): String =
        path.split('/').filter { it.isNotEmpty() }.joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    /** Turns an HTTP failure into something a person can act on. */
    fun fail(resp: Response, what: String): Nothing {
        val code = resp.code
        resp.close()
        if (code == 401) {
            // Nothing was sent: the server just wants a login. Something was sent: it's wrong.
            val sent = resp.request.header("Authorization") != null
            throw DriveAuthException(if (sent) "Wrong username or password" else "This server needs a password")
        }
        throw DriveException(
            when (code) {
                403 -> "Access denied (403). Check the username and permissions."
                429 -> "Too many wrong passwords. The server is refusing this phone; wait 5 minutes and try again."
                404 -> "$what not found (404). Check the address."
                405 -> "This address doesn't speak WebDAV (405)"
                else -> "$what failed: HTTP $code"
            }
        )
    }

    fun friendly(e: Exception, address: String): DriveException = when (e) {
        is DriveException -> e
        is java.net.UnknownHostException -> DriveUnreachableException("Can't find \"$address\" on this Wi-Fi.", e)
        is java.net.ConnectException, is java.net.NoRouteToHostException ->
            DriveUnreachableException("Nothing answered at $address. It may be off, on another Wi-Fi, or its address changed.", e)
        is java.net.SocketTimeoutException -> DriveUnreachableException("$address took too long to answer", e)
        is java.net.SocketException ->
            if (Regex("down|unreach|no route", RegexOption.IGNORE_CASE).containsMatchIn(e.message ?: ""))
                DriveUnreachableException("Nothing answered at $address. It may be off, on another Wi-Fi, or its address changed.", e)
            else DriveException("The connection to $address was cut off. Try again.", e)
        is javax.net.ssl.SSLException -> DriveException("Secure connection failed. Try http:// instead of https://", e)
        else -> DriveException(e.message ?: e.javaClass.simpleName, e)
    }

    fun openRanged(request: Request.Builder, offset: Long, what: String): RemoteStream {
        if (offset > 0) request.header("Range", "bytes=$offset-")
        val resp = client.newCall(request.build()).execute()
        if (!resp.isSuccessful) fail(resp, what)
        val body = resp.body ?: run { resp.close(); throw DriveException("$what: empty response") }
        val total = if (resp.code == 206) {
            resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
        } else body.contentLength()
        var stream = body.byteStream()
        if (offset > 0 && resp.code == 200) {
            // Server ignored Range: skip forward ourselves.
            var left = offset
            while (left > 0) {
                val s = stream.skip(left)
                if (s <= 0) break
                left -= s
            }
        }
        return RemoteStream(stream, total) { resp.close() }
    }
}

/** The MobileDigger / Pi library server: GET /library/list?path=… returning {dirs, files}. */
class MobileDiggerServerClient(private val drive: NetworkDrive) : DriveClient {
    private val base: String = drive.address.trim().removeSuffix("/").let {
        if (it.startsWith("http://") || it.startsWith("https://")) it else "http://$it"
    }

    private fun req(url: String) = Request.Builder().url(url).apply {
        if (drive.password.isNotBlank()) {
            // Current servers: Basic auth with the dashboard password (any username).
            // Older ones only looked at the X-Dashboard-Password header.
            header("Authorization", Credentials.basic(drive.username.ifBlank { "mobiledigger" }, drive.password, Charsets.UTF_8))
            runCatching { header("X-Dashboard-Password", drive.password) } // throws on non-ASCII
        }
    }

    /**
     * Folders and tracks come from the library server: it has the REAL names. Samba can't show
     * names it considers invalid (e.g. a folder ending in a space) and invents 8.3 names like
     * "BVFMH7~K" for them; the server knows no such path, so every track in there failed (404).
     * The server only reports audio, so archives (.zip/.rar/.7z) are added from the SMB share
     * when write access is set up. If the server is down, SMB is used for everything.
     */
    override fun list(path: String): List<RemoteEntry> {
        val fromServer = try { serverList(path) } catch (e: Exception) {
            val smb = runCatching { writer }.getOrNull() ?: throw e
            com.example.mobiledigger.util.CrashLogger.log("MobileDiggerServerClient", "Server listing failed, using SMB", e)
            return smb.list(rel(path))
        }
        if (drive.writeShare.isBlank() || writerBroken) return fromServer
        val archives = try {
            w().list(rel(path)).filter { !it.isDir && DriveClients.isArchive(it.name) }
        } catch (e: Exception) {
            com.example.mobiledigger.util.CrashLogger.log("MobileDiggerServerClient", "SMB archive listing failed for $path", e)
            // Share gone or login refused: don't reconnect for every folder of a big library.
            if (path.isBlank() || e is DriveAuthException || e is DriveUnreachableException || writerError != null || "No share" in (e.message ?: "")) writerBroken = true
            emptyList()
        }
        val known = fromServer.mapTo(HashSet()) { it.name }
        return fromServer + archives.filter { it.name !in known }
    }

    private fun serverList(path: String): List<RemoteEntry> = try {
        val q = URLEncoder.encode(path.trim('/'), "UTF-8").replace("+", "%20")
        Http.client.newCall(req("$base/library/list?path=$q").build()).execute().use { resp ->
            if (!resp.isSuccessful) Http.fail(resp, "Folder")
            val json = JSONObject(resp.body?.string() ?: "{}")
            val out = mutableListOf<RemoteEntry>()
            json.optJSONArray("dirs")?.let { a ->
                for (i in 0 until a.length()) {
                    val d = a.optJSONObject(i) ?: continue
                    val p = d.optString("path").takeIf { it.isNotEmpty() } ?: continue
                    out.add(RemoteEntry(d.optString("name").ifEmpty { p.substringAfterLast('/') }, p.trim('/'), true, 0))
                }
            }
            json.optJSONArray("files")?.let { a ->
                for (i in 0 until a.length()) {
                    val f = a.optJSONObject(i) ?: continue
                    val name = f.optString("name").takeIf { it.isNotEmpty() } ?: continue
                    // Prefer the library-relative "path" (same layout as the SMB share); older
                    // servers only send their own raw URL.
                    val rel = f.optString("path").takeIf { it.isNotEmpty() }?.trim('/')
                    val url = f.optString("url").takeIf { it.isNotEmpty() }
                    val p = rel ?: url ?: continue
                    out.add(RemoteEntry(name, p, false, f.optLong("size", 0L)))
                }
            }
            out
        }
    } catch (e: Exception) { throw Http.friendly(e, drive.address) }

    override fun open(path: String, offset: Long): RemoteStream {
        // The server only serves audio; archives and other files come from the SMB share.
        if (canWrite && !DriveClients.isAudio(path)) return w().open(rel(path), offset)
        return serverOpen(path, offset)
    }

    private fun serverOpen(path: String, offset: Long): RemoteStream = try {
        val url = when {
            path.startsWith("http") -> path
            path.startsWith("/") -> "$base/${Http.encodeSegments(path)}"          // legacy raw server URL
            else -> "$base/library/files/${Http.encodeSegments(path)}"           // library-relative path
        }
        Http.openRanged(req(url), offset, "File")
    } catch (e: Exception) { throw Http.friendly(e, drive.address) }

    @Volatile private var writerBroken = false

    private var writerClient: SmbDriveClient? = null
    private var writerError: DriveException? = null

    private fun smb(root: String) = SmbDriveClient(
        NetworkDrive(
            id = drive.id, name = drive.name, type = DriveType.SMB,
            address = java.net.URI(base).host ?: drive.address.substringBefore(':'),
            share = shareName, username = drive.writeUser, password = drive.writePassword
        ), root
    )
    private val shareName = drive.writeShare.trim().trim('/', '\\').replace('\\', '/').substringBefore('/')
    private val shareFolder = drive.writeShare.trim().trim('/', '\\').replace('\\', '/').substringAfter('/', "")

    /**
     * Writes go to the SMB share on the same machine, if one is configured ("share" or
     * "share/folder"). With just a share name, the library may be the share itself or a folder in
     * it (music/TelegramMusic), so its place is found by comparing folder names with the server's.
     * Writing into a share that doesn't hold the library would touch the wrong files: refused.
     */
    private val writer: SmbDriveClient?
        @Synchronized get() {
            if (drive.writeShare.isBlank()) return null
            writerClient?.let { return it }
            writerError?.let { throw it }
            val root = if (shareFolder.isNotEmpty()) shareFolder else findLibrary()
            return smb(root).also { writerClient = it }
        }

    private fun findLibrary(): String {
        val top = serverList("").filter { it.isDir }.map { it.name }.toSet()
        val probe = smb("")
        try {
            val dirs = probe.list("").filter { it.isDir }.map { it.name }
            if (top.isEmpty()) return ""
            val need = minOf(3, top.size)
            if (dirs.count { it in top } >= need) return ""
            return dirs.map { d -> d to runCatching { probe.list(d) }.getOrDefault(emptyList()).count { it.isDir && it.name in top } }
                .filter { it.second >= need }.maxByOrNull { it.second }?.first
                ?: throw DriveException(
                    "The shared folder \"$shareName\" doesn't hold this music library. Pick another one, or add the folder: $shareName/Folder"
                ).also { writerError = it }
        } finally { runCatching { probe.close() } }
    }

    /** Checks write access; returns the exact "share" or "share/folder" that holds the library. */
    fun writeLocation(): String {
        val root = shareFolder.ifEmpty { findLibrary() }
        val c = smb(root)
        try { c.list("") } finally { runCatching { c.close() } }
        return if (root.isEmpty()) shareName else "$shareName/$root"
    }

    override val canWrite: Boolean get() = drive.writeShare.isNotBlank()
    private fun w(): SmbDriveClient = writer ?: throw DriveException(
        "${drive.name.ifBlank { "This server" }} is read-only. Turn on \"Write access\" for it under Network drives to delete or unpack files."
    )
    private fun rel(path: String) = if (path.startsWith("/library/files/")) path.removePrefix("/library/files/") else path.trim('/')
    override fun delete(path: String) = w().delete(rel(path))
    override fun space(): Pair<Long, Long>? = runCatching { writer?.space() }.getOrNull()
    override fun rename(path: String, newName: String): String = w().rename(rel(path), newName)
    override fun deleteFolder(path: String) = w().deleteFolder(rel(path))
    override fun mkdirs(path: String) = w().mkdirs(rel(path))
    override fun write(path: String, input: java.io.InputStream, length: Long) = w().write(rel(path), input, length)
    @Synchronized override fun close() { runCatching { writerClient?.close() } }
}

/** Plain WebDAV (RFC 4918): PROPFIND Depth 1 for listing, ranged GET for reading, Basic auth. */
class WebDavClient(private val drive: NetworkDrive) : DriveClient {
    private val base: String = drive.address.trim().removeSuffix("/").let {
        if (it.startsWith("http://") || it.startsWith("https://")) it else "http://$it"
    }
    private val basePath: String = runCatching { java.net.URI(base).rawPath ?: "" }.getOrDefault("")
        .let { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.trimEnd('/')

    private fun req(path: String) = Request.Builder()
        .url(if (path.isBlank()) "$base/" else "$base/${Http.encodeSegments(path)}")
        .apply { if (drive.username.isNotBlank()) header("Authorization", Credentials.basic(drive.username, drive.password)) }

    override fun list(path: String): List<RemoteEntry> = try {
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>"""
        val folderUrl = req(path).build().url.toString().let { if (it.endsWith("/")) it else "$it/" }
        val request = Request.Builder().url(folderUrl)
            .apply { if (drive.username.isNotBlank()) header("Authorization", Credentials.basic(drive.username, drive.password)) }
            .header("Depth", "1")
            .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .build()
        Http.client.newCall(request).execute().use { resp ->
            if (resp.code != 207 && !resp.isSuccessful) Http.fail(resp, "Folder")
            parse(resp.body?.string() ?: "", path.trim('/'))
        }
    } catch (e: Exception) { throw Http.friendly(e, drive.address) }

    private fun parse(xml: String, folder: String): List<RemoteEntry> {
        val out = mutableListOf<RemoteEntry>()
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        p.setInput(xml.reader())
        var href: String? = null
        var isDir = false
        var size = 0L
        var tag = ""
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = p.name
                    if (tag == "response") { href = null; isDir = false; size = 0L }
                    if (tag == "collection") isDir = true
                }
                XmlPullParser.TEXT -> {
                    val t = p.text.trim()
                    if (t.isNotEmpty()) when (tag) {
                        "href" -> href = t
                        "getcontentlength" -> size = t.toLongOrNull() ?: 0L
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (p.name == "response" && href != null) {
                        val full = URLDecoder.decode(
                            (runCatching { java.net.URI(href).rawPath }.getOrNull() ?: href!!).replace("+", "%2B"), "UTF-8"
                        ).trimEnd('/')
                        val rel = full.removePrefix(basePath).trim('/')
                        if (rel != folder && rel.isNotEmpty()) {
                            out.add(RemoteEntry(rel.substringAfterLast('/'), rel, isDir, size))
                        }
                    }
                    tag = ""
                }
            }
        }
        return out
    }

    override fun open(path: String, offset: Long): RemoteStream = try {
        Http.openRanged(req(path), offset, "File")
    } catch (e: Exception) { throw Http.friendly(e, drive.address) }

    override fun rename(path: String, newName: String): String = try {
        val target = joinPath(path.trim('/').substringBeforeLast('/', ""), newName)
        val r = req(path).header("Destination", req(target).build().url.toString()).header("Overwrite", "F")
            .method("MOVE", null).build()
        Http.client.newCall(r).execute().use { resp -> if (!resp.isSuccessful) Http.fail(resp, "Rename") }
        target
    } catch (e: Exception) { throw Http.friendly(e, drive.address) }

    override fun delete(path: String) = try {
        Http.client.newCall(req(path).delete().build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404) Http.fail(resp, "Delete")
        }
    } catch (e: Exception) { throw Http.friendly(e, drive.address) }

    override fun deleteFolder(path: String) = try {
        val url = req(path).build().url.toString().let { if (it.endsWith("/")) it else "$it/" }
        val r = Request.Builder().url(url)
            .apply { if (drive.username.isNotBlank()) header("Authorization", Credentials.basic(drive.username, drive.password)) }
            .delete().build()
        Http.client.newCall(r).execute().use { resp -> if (!resp.isSuccessful && resp.code != 404) Http.fail(resp, "Delete folder") }
    } catch (e: Exception) { throw Http.friendly(e, drive.address) }

    override fun mkdirs(path: String) {
        var cur = ""
        for (seg in path.trim('/').split('/').filter { it.isNotEmpty() }) {
            cur = joinPath(cur, seg)
            try {
                val url = req(cur).build().url.toString().let { if (it.endsWith("/")) it else "$it/" }
                val r = Request.Builder().url(url)
                    .apply { if (drive.username.isNotBlank()) header("Authorization", Credentials.basic(drive.username, drive.password)) }
                    .method("MKCOL", null).build()
                Http.client.newCall(r).execute().use { resp ->
                    // 405 = already exists
                    if (!resp.isSuccessful && resp.code != 405) Http.fail(resp, "Create folder")
                }
            } catch (e: Exception) { throw Http.friendly(e, drive.address) }
        }
    }

    override fun write(path: String, input: java.io.InputStream, length: Long) = try {
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = length
            override fun writeTo(sink: okio.BufferedSink) { input.copyTo(sink.outputStream(), 128 * 1024) }
        }
        Http.client.newCall(req(path).put(body).build()).execute().use { resp ->
            if (!resp.isSuccessful) Http.fail(resp, "Upload")
        }
    } catch (e: Exception) { throw Http.friendly(e, drive.address) }
}
