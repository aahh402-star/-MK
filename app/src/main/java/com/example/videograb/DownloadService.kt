package com.example.videograb

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

data class JobSummary(val id: Long, val title: String, val playlist: Boolean)

object Hub {
    @Volatile var active = false
    @Volatile var progress = 0
    @Volatile var indeterminate = false
    @Volatile var text = ""
    @Volatile var speedEta = ""
    @Volatile var currentJobId = -1L
    @Volatile var waiting = 0
    @Volatile var queueItems: List<JobSummary> = emptyList()
    @Volatile var listener: (() -> Unit)? = null

    fun post() {
        listener?.invoke()
    }
}

object Engine {
    @Volatile private var ok = false
    private val updating = AtomicBoolean(false)
    private var updateCheckedThisSession = false

    @Synchronized
    fun ensure(app: Application) {
        if (ok) return
        YoutubeDL.getInstance().init(app)
        FFmpeg.getInstance().init(app)
        ok = true
    }

    // Never blocks fetch or download; runs update check once in a separate background thread
    fun ensureUpdated(app: Application) {
        ensure(app)
        if (updateCheckedThisSession || !updating.compareAndSet(false, true)) return
        val sp = app.getSharedPreferences("engine", Context.MODE_PRIVATE)
        val last = sp.getLong("upd", 0L)
        if (System.currentTimeMillis() - last <= 24L * 3600L * 1000L) {
            updateCheckedThisSession = true
            updating.set(false)
            return
        }
        updateCheckedThisSession = true
        thread {
            try {
                YoutubeDL.getInstance().updateYoutubeDL(app)
                sp.edit().putLong("upd", System.currentTimeMillis()).apply()
            } catch (_: Exception) {
                // Back off for 6 hours on failure so we don't slow down every launch
                sp.edit().putLong("upd", System.currentTimeMillis() - 18L * 3600L * 1000L).apply()
            } finally {
                updating.set(false)
            }
        }
    }

    fun findFfmpegBinary(context: Context): File? {
        val nativeCandidate = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        if (nativeCandidate.exists() && nativeCandidate.canExecute()) return nativeCandidate
        val pkgDir = File(context.filesDir, "youtubedl-android/packages/ffmpeg")
        if (pkgDir.exists()) {
            pkgDir.walkTopDown().firstOrNull { f ->
                f.isFile && (f.name == "ffmpeg" || f.name == "libffmpeg.so") && f.canExecute()
            }?.let { return it }
        }
        return null
    }
}

object Store {
    private fun sp(c: Context) = c.getSharedPreferences("hist", Context.MODE_PRIVATE)

    @Synchronized
    fun add(c: Context, name: String, uri: String, mime: String, sizeBytes: Long, isAudio: Boolean) {
        val old = JSONArray(sp(c).getString("list", "[]") ?: "[]")
        val out = JSONArray()
        out.put(
            JSONObject()
                .put("n", name)
                .put("u", uri)
                .put("m", mime)
                .put("t", System.currentTimeMillis())
                .put("s", sizeBytes)
                .put("a", isAudio)
        )
        for (i in 0 until minOf(old.length(), 149)) {
            val prev = old.getJSONObject(i)
            if (prev.optString("u") != uri) out.put(prev)
        }
        sp(c).edit().putString("list", out.toString()).apply()
    }

    @Synchronized
    fun all(c: Context): List<JSONObject> {
        val a = JSONArray(sp(c).getString("list", "[]") ?: "[]")
        val r = ArrayList<JSONObject>(a.length())
        for (i in 0 until a.length()) r.add(a.getJSONObject(i))
        return r
    }

    @Synchronized
    fun remove(c: Context, uri: String) {
        val a = JSONArray(sp(c).getString("list", "[]") ?: "[]")
        val out = JSONArray()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("u") != uri) out.put(o)
        }
        sp(c).edit().putString("list", out.toString()).apply()
    }

    @Synchronized
    fun clear(c: Context) {
        sp(c).edit().remove("list").apply()
    }
}

class DownloadService : Service() {

    class Job(
        val id: Long,
        val url: String,
        val q: Int,
        val playlist: Boolean,
        val title: String
    )

    companion object {
        const val CH = "dl"
        const val CH_DONE = "done"
        const val ID = 1
        const val PID = "dl"
        private val JOB_SEQ = AtomicLong(1L)
        private val ITEM = Regex("(?:item|video) (\\d+) of (\\d+)")
        private val SPEED = Regex("at\\s+([^\\s]+/s)")
        private val ETA = Regex("ETA\\s+([0-9:]+)")
        private const val COPY_BUFFER_SIZE = 256 * 1024
    }

    private val queue = LinkedBlockingQueue<Job>()
    private val lock = Any()
    private var worker: Thread? = null
    @Volatile private var activeJobId = -1L
    @Volatile private var cancelledJobId = -1L
    @Volatile private var lastId = 0
    @Volatile private var lastPct = -1
    @Volatile private var lastUpdateMs = 0L
    private var doneId = 100

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastId = startId

        when (intent?.getStringExtra("cmd")) {
            "cancel" -> {
                cancelledJobId = activeJobId
                try {
                    YoutubeDL.getInstance().destroyProcessById(PID)
                } catch (_: Exception) {
                }
                if (worker == null) stopSelf(startId)
                return START_NOT_STICKY
            }
            "remove" -> {
                val targetId = intent.getLongExtra("jobId", -1L)
                synchronized(lock) {
                    queue.removeAll { it.id == targetId }
                    publishQueue()
                }
                return START_NOT_STICKY
            }
            "clear_queue" -> {
                synchronized(lock) {
                    queue.clear()
                    publishQueue()
                }
                return START_NOT_STICKY
            }
        }

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH, "التنزيلات", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DONE, "اكتمال التنزيل", NotificationManager.IMPORTANCE_DEFAULT)
        )
        startForeground(
            ID,
            notif("جاري التجهيز...", "", 0, true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val url = intent?.getStringExtra("url")
        if (!url.isNullOrBlank()) {
            val rawTitle = intent.getStringExtra("title") ?: ""
            val job = Job(
                id = JOB_SEQ.getAndIncrement(),
                url = url,
                q = intent.getIntExtra("q", 0),
                playlist = intent.getBooleanExtra("pl", false),
                title = rawTitle.ifBlank { if (intent.getBooleanExtra("pl", false)) "قائمة تشغيل" else "فيديو" }
            )
            synchronized(lock) {
                queue.add(job)
                publishQueue()
            }
        }
        startWorker()
        return START_NOT_STICKY
    }

    private fun publishQueue() {
        val snapshot = queue.map { JobSummary(it.id, it.title, it.playlist) }
        Hub.waiting = snapshot.size
        Hub.queueItems = snapshot
        Hub.post()
    }

    private fun startWorker() {
        synchronized(lock) {
            if (worker != null) return
            worker = thread {
                while (true) {
                    val job: Job?
                    synchronized(lock) {
                        job = queue.poll()
                        if (job == null) worker = null
                        publishQueue()
                    }
                    val j = job ?: break
                    process(j)
                }
                activeJobId = -1L
                Hub.currentJobId = -1L
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(lastId)
            }
        }
    }

    private fun hasFiles(dir: File): Boolean =
        dir.listFiles()?.any { !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") } == true

    private fun process(job: Job) {
        activeJobId = job.id
        Hub.currentJobId = job.id
        lastPct = -1
        lastUpdateMs = 0L
        val name = job.title
        setState(true, 0, true, "جاري التجهيز: $name", "")

        val dir = File(cacheDir, "dl_${job.id}")
        dir.deleteRecursively()
        dir.mkdirs()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoGrab:dl").apply {
            setReferenceCounted(false)
            acquire(15L * 60L * 1000L)
        }

        try {
            Engine.ensure(application)
            try {
                doDownload(job, dir, name)
            } catch (e: Exception) {
                if (cancelledJobId == job.id) throw e
                if (!(job.playlist && hasFiles(dir))) {
                    lastPct = -1
                    setState(true, 0, true, "إعادة المحاولة: $name", "")
                    dir.deleteRecursively()
                    dir.mkdirs()
                    try {
                        doDownload(job, dir, name)
                    } catch (e2: Exception) {
                        if (cancelledJobId == job.id || !(job.playlist && hasFiles(dir))) throw e2
                    }
                }
            }

            setState(true, 100, true, "جاري الحفظ...", "")
            var count = 0
            var lastName = ""
            val files = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
            for (f in files) {
                if (f.name.endsWith(".part") || f.name.endsWith(".ytdl")) continue
                val saved = saveAndDeleteTemp(f)
                if (saved) {
                    count++
                    lastName = f.nameWithoutExtension
                }
            }
            if (count > 0) {
                val shortMsg = if (count > 1) "تم تنزيل $count ملفات ✅" else "تم ✅ $lastName"
                finish(shortMsg, "$shortMsg\nانحفظ بمجلد Download/VideoGrab")
            } else {
                finish("ما انحفظ شي ❌", "ما انحفظ شي ❌ جرب جودة ثانية")
            }
        } catch (e: Exception) {
            if (cancelledJobId == job.id) {
                finish("تم إلغاء: $name", "تم إلغاء: $name")
            } else {
                val msg = (e.message ?: "").take(400)
                finish("فشل التنزيل ❌", "فشل التنزيل ❌\n$msg")
            }
        } finally {
            try {
                if (wakeLock.isHeld) wakeLock.release()
            } catch (_: Exception) {
            }
            dir.deleteRecursively()
        }
    }

    private fun doDownload(job: Job, dir: File, name: String) {
        val req = YoutubeDLRequest(job.url)
        val tpl = if (job.playlist) "%(playlist_index)s - %(title).70s.%(ext)s"
        else "%(title).80s.%(ext)s"
        req.addOption("-o", dir.absolutePath + "/" + tpl)

        when (job.q) {
            -1 -> {
                req.addOption("-f", "ba/b")
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
                req.addOption("--audio-quality", "0")
            }
            -2 -> {
                req.addOption("-f", "ba[ext=m4a]/ba/b")
                req.addOption("-x")
                req.addOption("--audio-format", "m4a")
            }
            else -> {
                val sel = if (job.q == 0) "bv*+ba/b"
                else "bv*[height<=${job.q}]+ba/b[height<=${job.q}]/b"
                req.addOption("-f", sel)
                req.addOption("-S", "res,vcodec:h264,acodec:m4a")
                req.addOption("--merge-output-format", "mp4")
            }
        }
        req.addOption("--no-warnings")
        req.addOption("--no-mtime")
        req.addOption("--socket-timeout", "10")
        req.addOption("--extractor-retries", "1")
        req.addOption("-N", "8")
        req.addOption("--http-chunk-size", "10M")
        req.addOption("--retries", "3")
        req.addOption("--fragment-retries", "3")
        if (job.playlist) {
            req.addOption("--yes-playlist")
            req.addOption("--ignore-errors")
        } else {
            req.addOption("--no-playlist")
        }

        var item = ""
        YoutubeDL.getInstance().execute(req, PID) { progress, _, line ->
            val m = ITEM.find(line)
            if (m != null) item = "عنصر ${m.groupValues[1]} من ${m.groupValues[2]} • "
            val sp = SPEED.find(line)?.groupValues?.get(1)
            val eta = ETA.find(line)?.groupValues?.get(1)
            val meta = buildString {
                if (!sp.isNullOrEmpty()) append("السرعة: $sp")
                if (!eta.isNullOrEmpty()) {
                    if (isNotEmpty()) append("  •  ")
                    append("المتبقي: $eta")
                }
            }
            if (line.contains("[Merger]") || line.contains("[ExtractAudio]") || line.contains("[VideoRemuxer]")) {
                setState(true, 99, true, "جاري الدمج والتجهيز: $name", "")
                return@execute
            }
            val p = progress.toInt().coerceIn(0, 100)
            val now = System.currentTimeMillis()
            if (p != lastPct || now - lastUpdateMs >= 650L) {
                lastPct = p
                lastUpdateMs = now
                setState(true, p, false, "$item$name ($p%)", meta)
            }
        }
    }

    private fun saveAndDeleteTemp(f: File): Boolean {
        val ext = f.extension.lowercase()
        var mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "video/mp4"
        if (ext == "mp3") mime = "audio/mpeg"
        if (ext == "m4a") mime = "audio/mp4"
        if (ext == "wav") mime = "audio/wav"
        val isAudio = mime.startsWith("audio/")
        val sizeBytes = f.length()

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, f.name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/VideoGrab")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return false
        return try {
            val out = contentResolver.openOutputStream(uri) ?: run {
                contentResolver.delete(uri, null, null)
                return false
            }
            out.use { stream ->
                f.inputStream().use { input ->
                    val buf = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        stream.write(buf, 0, read)
                    }
                    stream.flush()
                }
            }
            val ready = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            contentResolver.update(uri, ready, null, null)
            Store.add(this, f.nameWithoutExtension, uri.toString(), mime, sizeBytes, isAudio)
            f.delete()
            true
        } catch (_: Exception) {
            try {
                contentResolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun setState(active: Boolean, p: Int, indet: Boolean, text: String, speedEta: String) {
        Hub.active = active
        Hub.progress = p
        Hub.indeterminate = indet
        Hub.text = text
        Hub.speedEta = speedEta
        Hub.post()
        getSystemService(NotificationManager::class.java).notify(ID, notif(text, speedEta, p, indet))
    }

    private fun finish(shortMsg: String, fullMsg: String) {
        Hub.active = false
        Hub.progress = 0
        Hub.indeterminate = false
        Hub.speedEta = ""
        Hub.text = fullMsg
        Hub.post()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("العرداوي")
            .setContentText(shortMsg)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(doneId++, n)
    }

    private fun notif(text: String, speedEta: String, p: Int, indet: Boolean): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val cancelIntent = Intent(this, DownloadService::class.java).putExtra("cmd", "cancel")
        val cancel = PendingIntent.getService(this, 1, cancelIntent, flags)
        val action = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "إلغاء",
            cancel
        ).build()
        val body = if (speedEta.isNotEmpty()) "$text • $speedEta" else text.replace("\n", " • ")
        return Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("العرداوي")
            .setContentText(body)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, p, indet)
            .addAction(action)
            .build()
    }
}
