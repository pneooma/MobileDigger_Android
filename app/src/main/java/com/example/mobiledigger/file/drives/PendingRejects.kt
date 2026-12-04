package com.example.mobiledigger.file.drives

import com.example.mobiledigger.util.CrashLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A drive track the user rejected. The file is still on the drive until "Delete rejected". */
data class PendingReject(
    val driveId: String, val path: String, val name: String, val size: Long, val time: Long
) {
    val key: String get() = "$driveId/$path"
}

/**
 * Rejected tracks that live on drives (network / USB). Rejecting only writes the mark here: nothing
 * is copied to the phone and nothing is deleted until the user deletes the Rejected list.
 */
object PendingRejects {
    private var file: File? = null
    private val items = LinkedHashMap<String, PendingReject>()

    @Synchronized
    fun init(dir: File) {
        val f = File(dir, "pending_rejects.json")
        if (file == f) return
        file = f
        items.clear()
        runCatching {
            if (!f.exists()) return@runCatching
            val a = JSONArray(f.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val p = PendingReject(o.getString("drive"), o.getString("path"), o.getString("name"), o.optLong("size"), o.optLong("time"))
                items[p.key] = p
            }
        }.onFailure { CrashLogger.log("PendingRejects", "Couldn't read the list", it) }
    }

    /** Remembers the mark on disk. Returns false if it couldn't be saved (then it isn't kept at all). */
    @Synchronized
    fun add(p: PendingReject): Boolean {
        val q = p.copy(path = p.path.trim('/'))
        val old = items.put(q.key, q)
        if (save()) return true
        if (old == null) items.remove(q.key) else items[q.key] = old
        return false
    }

    @Synchronized
    fun remove(driveId: String, path: String): PendingReject? =
        items.remove("$driveId/${path.trim('/')}")?.also { save() }

    @Synchronized
    fun removeAll(done: Collection<PendingReject>) {
        if (done.isEmpty()) return
        done.forEach { items.remove(it.key) }
        save()
    }

    @Synchronized
    fun forgetDrive(driveId: String) {
        if (items.values.removeAll { it.driveId == driveId }) save()
    }

    @Synchronized
    fun contains(driveId: String, path: String) = "$driveId/${path.trim('/')}" in items

    @Synchronized
    fun all(): List<PendingReject> = items.values.toList()

    private fun save(): Boolean = runCatching {
        val f = file ?: return false
        val a = JSONArray()
        items.values.forEach {
            a.put(JSONObject().put("drive", it.driveId).put("path", it.path).put("name", it.name).put("size", it.size).put("time", it.time))
        }
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(a.toString())
        if (!tmp.renameTo(f)) throw java.io.IOException("rename failed")
        true
    }.onFailure { CrashLogger.log("PendingRejects", "Couldn't save the list", it) }.getOrDefault(false)
}

/** Deletes marked tracks from one drive, and checks on the drive that they're really gone. */
object RejectDeleter {
    class Result {
        val deleted = mutableListOf<PendingReject>()
        /** Not on the drive any more (removed some other way): nothing to do. */
        val alreadyGone = mutableListOf<PendingReject>()
        val failed = mutableListOf<Pair<PendingReject, String>>()
    }

    fun run(client: DriveClient, items: List<PendingReject>, release: (PendingReject) -> Unit = {}, recheckMs: Long = 700, onEach: () -> Unit = {}): Result {
        val out = Result()
        var offline: String? = null
        for ((folder, group) in items.groupBy { it.path.trim('/').substringBeforeLast('/', "") }) {
            fun fail(list: List<PendingReject>, why: String) = list.forEach { out.failed += it to why; onEach() }
            val down = offline
            if (down != null) { fail(group, down); continue }
            val before = try { client.list(folder).filter { !it.isDir }.associateBy { it.path.trim('/') } } catch (e: Exception) {
                if (e is DriveUnreachableException || e is DriveAuthException) offline = e.message
                fail(group, e.message ?: "Couldn't open its folder")
                continue
            }
            val tried = mutableListOf<PendingReject>()
            for (p in group) {
                val there = before[p.path.trim('/')]
                when {
                    there == null -> { out.alreadyGone += p; onEach() }
                    // Same name, different file (e.g. replaced since): not the one that was rejected.
                    p.size > 0 && there.size > 0 && p.size != there.size -> fail(listOf(p), "The file changed since you rejected it")
                    else -> try { release(p); client.delete(there.path); tried += p } catch (e: Exception) { fail(listOf(p), e.message ?: "The drive refused") }
                }
            }
            if (tried.isEmpty()) continue
            // Trust the drive, not the call: look again. A server finishes a delete only when nobody
            // has the file open any more, so give it a few seconds.
            fun left() = try { client.list(folder).mapTo(HashSet()) { it.path.trim('/') } } catch (_: Exception) { null }
            var after = left()
            var checks = 0
            while (after != null && tried.any { it.path.trim('/') in after!! } && checks++ < 6) {
                Thread.sleep(recheckMs)
                after = left()
            }
            tried.forEach {
                if (after != null && it.path.trim('/') in after!!) out.failed += it to "Something still has it open. Try again in a minute" else out.deleted += it
                onEach()
            }
        }
        return out
    }
}
