package com.example.mobiledigger.file.transfer

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.documentfile.provider.DocumentFile
import com.example.mobiledigger.MainActivity
import com.example.mobiledigger.file.drives.DriveClients
import com.example.mobiledigger.file.drives.NetworkDrive
import com.example.mobiledigger.file.drives.RemoteEntry
import com.example.mobiledigger.util.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Live state of "Send Liked" (phone Liked folder → computer / drive). */
data class SendLikedUi(
    val label: String,
    val done: Int = 0, val total: Int = 0,
    val bytesDone: Long = 0, val bytesTotal: Long = 0,
    /** Bytes per second actually sent in this run (0 = not known yet). */
    val speed: Long = 0,
    /** Files being sent right now. */
    val current: List<String> = emptyList(),
    val skipped: Int = 0, val failed: Int = 0,
    val finished: Boolean = false, val stopped: Boolean = false
)

/**
 * Runs "Send Liked" in a process-wide scope with a foreground service, so it keeps going when the
 * app is closed, put in the background or the screen turns off (it used to live in the screen's
 * ViewModel and died with it).
 */
object SendLiked {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<SendLikedUi?>(null)
    val state: StateFlow<SendLikedUi?> = _state.asStateFlow()
    private var job: Job? = null

    val running: Boolean get() = _state.value?.finished == false

    fun stop() { job?.cancel() }

    /** macOS reports accented names decomposed (NFD), Android keeps them composed (NFC). */
    private fun same(a: String, b: String) =
        a == b || Normalizer.normalize(a, Normalizer.Form.NFC) == Normalizer.normalize(b, Normalizer.Form.NFC)

    /**
     * Copies (or moves) [liked], subfolders included, into "Liked" at the top of [dst]. Files already
     * there with the same size are skipped, so running it again only sends what's new. On a move each
     * phone file is deleted only after the copy on the drive has the right size.
     * [onDone] gets the URIs removed from the phone and a one-line summary.
     */
    fun start(app: Application, liked: DocumentFile, dst: NetworkDrive, move: Boolean, onDone: (Set<Uri>, String) -> Unit): Boolean {
        if (running) return false
        val label = "${if (move) "Moving" else "Copying"} Liked to ${dst.name}"
        _state.value = SendLikedUi(label)
        runCatching { app.startForegroundService(Intent(app, SendLikedService::class.java)) }
        job = scope.launch {
            val workers = if (dst.type.isNetwork) 3 else 1   // one stream rarely fills the Wi-Fi
            val clients = List(workers) { DriveClients.create(dst) }
            val failed = AtomicInteger(); val skipped = AtomicInteger(); val done = AtomicInteger()
            val bytesDone = AtomicLong()   // handled, skipped included
            val bytesSent = AtomicLong()   // actually sent this run
            val current = Collections.synchronizedList(mutableListOf<String>())
            val moved = Collections.synchronizedSet(mutableSetOf<Uri>())
            var total = 0; var bytesTotal = 0L
            val started = System.currentTimeMillis()
            fun snapshot(finished: Boolean = false, stopped: Boolean = false): SendLikedUi {
                val secs = (System.currentTimeMillis() - started) / 1000.0
                return SendLikedUi(
                    label, done.get(), total, bytesDone.get(), bytesTotal,
                    speed = if (secs >= 2) (bytesSent.get() / secs).toLong() else 0,
                    current = synchronized(current) { current.toList() },
                    skipped = skipped.get(), failed = failed.get(), finished = finished, stopped = stopped
                )
            }
            val ticker = launch { while (true) { delay(700); _state.value = snapshot() } }
            var summary: String
            try {
                val files = mutableListOf<Triple<String, DocumentFile, Long>>()
                fun walk(d: DocumentFile, rel: String, depth: Int) {
                    if (depth > 20) return
                    d.listFiles().forEach { f ->
                        val n = f.name ?: return@forEach
                        if (n.startsWith(".")) return@forEach
                        val r = if (rel.isEmpty()) n else "$rel/$n"
                        if (f.isDirectory) walk(f, r, depth + 1) else files += Triple(r, f, f.length())
                    }
                }
                walk(liked, "", 0)
                total = files.size; bytesTotal = files.sumOf { it.third }
                // Folders are made once, up front (so parallel workers don't race to create them)
                val c0 = clients[0]
                val parents = files.map { "Liked/${it.first}".substringBeforeLast('/') }.distinct()
                parents.forEach { runCatching { c0.mkdirs(it) } }
                val listings: Map<String, List<RemoteEntry>> = parents.associateWith { p -> runCatching { c0.list(p) }.getOrDefault(emptyList()) }
                val queue = ConcurrentLinkedQueue(files)
                val retryLater = ConcurrentLinkedQueue<Triple<String, DocumentFile, Long>>()

                /** Sends one file; throws on any problem (the caller decides whether to retry). */
                suspend fun sendOne(b: com.example.mobiledigger.file.drives.DriveClient, rel: String, f: DocumentFile, size: Long, counted: AtomicLong) {
                    val target = "Liked/$rel"
                    val parent = target.substringBeforeLast('/')
                    val name = target.substringAfterLast('/')
                    val raw = app.contentResolver.openInputStream(f.uri) ?: throw java.io.IOException("Can't read $rel")
                    val active = kotlin.coroutines.coroutineContext
                    val counting = object : java.io.FilterInputStream(raw) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (!active.isActive) throw java.io.InterruptedIOException("Stopped")
                            val n = super.read(b, off, len)
                            if (n > 0) { counted.addAndGet(n.toLong()); bytesSent.addAndGet(n.toLong()); bytesDone.addAndGet(n.toLong()) }
                            return n
                        }
                    }
                    counting.use { b.write(target, it, size) }
                    val there = b.list(parent).firstOrNull { same(it.name, name) }
                    if (there?.size != size) {
                        runCatching { b.delete(target) }
                        throw java.io.IOException("arrived as ${there?.size ?: "missing"} bytes, expected $size")
                    }
                }

                /**
                 * One file with patience: Wi-Fi dropouts of a few seconds (weak signal, the computer's
                 * Wi-Fi napping) are waited out — up to 5 tries over about 75 s — instead of failing
                 * every file that happens to be queued during the gap.
                 */
                suspend fun sendPatiently(b: com.example.mobiledigger.file.drives.DriveClient, rel: String, f: DocumentFile, size: Long, finalPass: Boolean): Boolean {
                    val name = rel.substringAfterLast('/')
                    var attempt = 0
                    while (true) {
                        val counted = AtomicLong()
                        current += name
                        try {
                            sendOne(b, rel, f, size, counted)
                            return true
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            // Undo this try's progress; it starts over
                            bytesDone.addAndGet(-counted.get())
                            attempt++
                            if (attempt >= 5) {
                                if (finalPass) CrashLogger.log("SendLiked", "Failed: $rel", ex)
                                return false
                            }
                            CrashLogger.log("SendLiked", "Retrying $rel (try ${attempt + 1}): ${ex.message}")
                            current -= name
                            val waiting = "$name · waiting for ${dst.name}, retrying"
                            current += waiting
                            try {
                                delay(5_000L * attempt)    // 5, 10, 15, 20 s
                                runCatching { b.close() }  // next call reconnects
                            } finally { current -= waiting }
                        } finally {
                            current -= name
                        }
                    }
                }

                coroutineScope {
                    clients.forEach { b ->
                        launch {
                            while (isActive) {
                                val item = queue.poll() ?: break
                                val (rel, f, size) = item
                                val target = "Liked/$rel"
                                val parent = target.substringBeforeLast('/')
                                val name = target.substringAfterLast('/')
                                if (listings[parent].orEmpty().any { same(it.name, name) && it.size == size }) {
                                    skipped.incrementAndGet(); bytesDone.addAndGet(size); done.incrementAndGet()
                                    continue
                                }
                                if (sendPatiently(b, rel, f, size, finalPass = false)) {
                                    if (move && f.delete()) moved += f.uri
                                    done.incrementAndGet()
                                } else retryLater += item   // one more go at the end
                            }
                        }
                    }
                }
                // Last pass for what didn't make it (one connection, after a pause)
                if (retryLater.isNotEmpty()) {
                    delay(10_000)
                    val b = clients[0]
                    runCatching { b.close() }
                    for ((rel, f, size) in retryLater) {
                        if (sendPatiently(b, rel, f, size, finalPass = true)) {
                            if (move && f.delete()) moved += f.uri
                        } else {
                            failed.incrementAndGet()
                            bytesDone.addAndGet(size)   // counted as handled
                        }
                        done.incrementAndGet()
                    }
                }
                ticker.cancel()
                _state.value = snapshot(finished = true)
                summary = "${if (move) "Moved" else "Copied"} ${total - failed.get() - skipped.get()} Liked files to ${dst.name}" +
                    (if (skipped.get() > 0) ", ${skipped.get()} were already there" else "") +
                    (if (failed.get() > 0) ". ${failed.get()} failed and stayed on the phone." else ".")
            } catch (ex: CancellationException) {
                ticker.cancel()
                _state.value = snapshot(finished = true, stopped = true)
                summary = "Stopped. Send Liked again any time; files already there are skipped."
            } catch (ex: Exception) {
                ticker.cancel()
                _state.value = SendLikedUi(label, finished = true)
                summary = "Couldn't send Liked to ${dst.name}: ${ex.message}"
                CrashLogger.log("SendLiked", "Send Liked failed", ex)
            }
            withContext(NonCancellable) {
                clients.forEach { runCatching { it.close() } }
                runCatching { onDone(moved.toSet(), summary) }
                delay(8000)
                if (_state.value?.finished == true) _state.value = null
            }
        }
        return true
    }
}

/** Keeps "Send Liked" alive in the background, with its progress in a notification. */
class SendLikedService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val channelId = "send_liked"
    private val notifId = 4712
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(channelId, "Sending Liked to a computer", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(notifId, build(SendLiked.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (wake == null) wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MobileDigger:sendLiked").apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
        if (wifi == null) wifi = runCatching {
            @Suppress("DEPRECATION")
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MobileDigger:sendLiked").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        scope.launch {
            SendLiked.state.collectLatest { st ->
                if (st == null || st.finished) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else getSystemService(NotificationManager::class.java).notify(notifId, build(st))
            }
        }
        return START_NOT_STICKY
    }

    private fun build(st: SendLikedUi?): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE
        )
        val frac = if (st == null || st.bytesTotal <= 0) 0f else st.bytesDone.toFloat() / st.bytesTotal
        val text = if (st == null || st.total == 0) "Listing tracks…" else
            "${st.done}/${st.total} tracks · ${TransferManager.fmt(st.bytesDone)} of ${TransferManager.fmt(st.bytesTotal)}" +
                (if (st.speed > 0) " · ${TransferManager.fmt(st.speed)}/s" else "")
        return Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(st?.label ?: "Sending Liked…")
            .setContentText(text)
            .setProgress(1000, (frac * 1000).toInt(), st == null || st.total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { wake?.release() }; runCatching { wifi?.release() }
        super.onDestroy()
    }
}
