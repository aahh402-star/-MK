package com.example.videograb

import android.Manifest
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.common.util.concurrent.ListenableFuture
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private class Opt(val label: String, val value: Int)
    private class Meta(
        val title: String,
        val uploader: String,
        val durationSec: Long,
        val thumbnail: String,
        val heights: List<Int>
    )

    private lateinit var btnClipboardHint: Button
    private lateinit var urlInput: EditText
    private lateinit var switchPlaylist: MaterialSwitch
    private var detectedClipUrl = ""
    private lateinit var previewRow: LinearLayout
    private lateinit var imgThumb: ImageView
    private lateinit var txtInfo: TextView
    private lateinit var txtMeta: TextView
    private lateinit var chipsBox: LinearLayout
    private lateinit var btnStart: Button
    private lateinit var progressCard: LinearLayout
    private lateinit var txtProgress: TextView
    private lateinit var txtSpeedEta: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnClearQueue: Button
    private lateinit var queueBox: LinearLayout

    private lateinit var miniProgress: ProgressBar
    private lateinit var miniPlayer: LinearLayout
    private lateinit var miniTitle: TextView
    private lateinit var miniPlayPause: Button
    private val miniTicker = object : Runnable {
        override fun run() {
            updateMiniProgress()
            ui.postDelayed(this, 800)
        }
    }

    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private val ui = Handler(Looper.getMainLooper())
    private val cache = HashMap<String, Meta>()
    private val thumbCache = LruCache<String, Bitmap>(24)
    private val defaultHeights = listOf(1080, 720, 480, 360)
    private var options = listOf<Opt>()
    private var selected = 0
    private var lastUrl = ""
    private var curTitle = ""
    private var fetchGen = 0
    private var wasActive = false
    private var searchRunnable: Runnable? = null

    private val uiPrefs by lazy { getSharedPreferences("ui_prefs", Context.MODE_PRIVATE) }

    private val miniListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            updateMiniPlayer()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val savedNight = uiPrefs.getInt("night_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        AppCompatDelegate.setDefaultNightMode(savedNight)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnClipboardHint = findViewById(R.id.btnClipboardHint)
        urlInput = findViewById(R.id.urlInput)
        switchPlaylist = findViewById(R.id.switchPlaylist)
        previewRow = findViewById(R.id.previewRow)
        imgThumb = findViewById(R.id.imgThumb)
        txtInfo = findViewById(R.id.txtInfo)
        txtMeta = findViewById(R.id.txtMeta)
        chipsBox = findViewById(R.id.chipsBox)
        btnStart = findViewById(R.id.btnStart)
        progressCard = findViewById(R.id.progressCard)
        txtProgress = findViewById(R.id.txtProgress)
        txtSpeedEta = findViewById(R.id.txtSpeedEta)
        progressBar = findViewById(R.id.progressBar)
        btnClearQueue = findViewById(R.id.btnClearQueue)
        queueBox = findViewById(R.id.queueBox)

        miniProgress = findViewById(R.id.miniProgress)
        miniPlayer = findViewById(R.id.miniPlayer)
        miniTitle = findViewById(R.id.miniTitle)
        miniPlayPause = findViewById(R.id.miniPlayPause)
        imgThumb.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
            }
        }
        imgThumb.clipToOutline = true

        styleUi()

        if (Build.VERSION.SDK_INT >= 33) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1
            )
        }

        thread {
            try {
                Engine.ensureUpdated(application)
            } catch (_: Exception) {
            }
        }

        urlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                onUrlChanged()
            }
        })

        switchPlaylist.setOnCheckedChangeListener { _, _ ->
            if (lastUrl.isNotEmpty()) {
                val u = lastUrl
                lastUrl = ""
                onUrlChangedFor(u)
            }
        }

        handleShare(intent)

        findViewById<Button>(R.id.btnThemeToggle).setOnClickListener {
            val cur = AppCompatDelegate.getDefaultNightMode()
            val next = if (cur == AppCompatDelegate.MODE_NIGHT_YES) {
                AppCompatDelegate.MODE_NIGHT_NO
            } else {
                AppCompatDelegate.MODE_NIGHT_YES
            }
            uiPrefs.edit().putInt("night_mode", next).apply()
            AppCompatDelegate.setDefaultNightMode(next)
        }

        btnClipboardHint.setOnClickListener {
            if (detectedClipUrl.isNotEmpty()) {
                urlInput.setText(detectedClipUrl)
                btnClipboardHint.visibility = View.GONE
            }
        }
        findViewById<Button>(R.id.btnPaste).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.text?.toString()
            if (text.isNullOrBlank()) toast("الحافظة فارغة") else urlInput.setText(text)
        }
        findViewById<Button>(R.id.btnHistory).setOnClickListener { showHistorySheet() }
        findViewById<Button>(R.id.btnOpenMusicPlayer).setOnClickListener {
            startActivity(Intent(this, MusicPlayerActivity::class.java))
        }
        btnStart.setOnClickListener { onStartClicked() }
        findViewById<Button>(R.id.btnCancel).setOnClickListener {
            startService(Intent(this, DownloadService::class.java).putExtra("cmd", "cancel"))
        }
        btnClearQueue.setOnClickListener {
            startService(Intent(this, DownloadService::class.java).putExtra("cmd", "clear_queue"))
        }

        miniTitle.setOnClickListener {
            startActivity(Intent(this, MusicPlayerActivity::class.java))
        }
        findViewById<Button>(R.id.miniBack).setOnClickListener {
            controller?.let { c -> c.seekTo((c.currentPosition - 10_000L).coerceAtLeast(0L)) }
        }
        miniPlayPause.setOnClickListener {
            controller?.let { c -> if (c.isPlaying) c.pause() else c.play() }
        }
        findViewById<Button>(R.id.miniForward).setOnClickListener {
            controller?.let { c ->
                val maxDur = if (c.duration > 0) c.duration else Long.MAX_VALUE
                c.seekTo((c.currentPosition + 10_000L).coerceAtMost(maxDur))
            }
        }
        findViewById<Button>(R.id.miniNext).setOnClickListener {
            controller?.seekToNextMediaItem()
        }
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                controller = future.get()
                controller?.addListener(miniListener)
                updateMiniPlayer()
            } catch (_: Exception) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        controller?.removeListener(miniListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controller = null
        controllerFuture = null
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        wasActive = Hub.active
        Hub.listener = {
            ui.post {
                refreshBar()
                if (wasActive && !Hub.active && Hub.text.isNotEmpty()) {
                    Toast.makeText(this, Hub.text, Toast.LENGTH_LONG).show()
                }
                wasActive = Hub.active
            }
        }
        refreshBar()
        updateMiniPlayer()
        checkClipboardHint()
        ui.post(miniTicker)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(miniTicker)
        Hub.listener = null
    }

    private fun checkClipboardHint() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
            val found = Regex("https?://\\S+").find(clipText)?.value ?: ""
            if (found.isNotEmpty() && found != currentUrl()) {
                detectedClipUrl = found
                btnClipboardHint.visibility = View.VISIBLE
            } else {
                btnClipboardHint.visibility = View.GONE
            }
        } catch (_: Exception) {
            btnClipboardHint.visibility = View.GONE
        }
    }

    // ---------------- التصميم ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun box(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun styleButton(id: Int, colorRes: Int) {
        val b = findViewById<Button>(id)
        b.background = box(ContextCompat.getColor(this, colorRes), 16)
    }

    private fun styleUi() {
        findViewById<View>(R.id.header).background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(
                ContextCompat.getColor(this, R.color.accent_primary),
                ContextCompat.getColor(this, R.color.accent_secondary)
            )
        ).apply { cornerRadius = dp(24).toFloat() }

        findViewById<Button>(R.id.btnThemeToggle).background = box(Color.parseColor("#33FFFFFF"), 14)

        val cardColor = ContextCompat.getColor(this, R.color.bg_card)
        findViewById<View>(R.id.card).background = box(cardColor, 24)
        progressCard.background = box(cardColor, 24)
        urlInput.background = box(ContextCompat.getColor(this, R.color.bg_chip), 14)

        styleButton(R.id.btnClipboardHint, R.color.accent_teal)
        styleButton(R.id.btnPaste, R.color.accent_primary)
        styleButton(R.id.btnHistory, R.color.accent_slate)
        styleButton(R.id.btnOpenMusicPlayer, R.color.accent_amber)
        styleButton(R.id.btnStart, R.color.accent_success)
        styleButton(R.id.btnCancel, R.color.accent_danger)
        styleButton(R.id.btnClearQueue, R.color.accent_slate)

        val teal = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_teal))
        progressBar.progressTintList = teal
        progressBar.indeterminateTintList = teal
        progressBar.progressBackgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.bg_surface_subtle))
    }

    private fun updateMiniPlayer() {
        val c = controller
        val has = c != null && c.mediaItemCount > 0 && c.currentMediaItem != null
        if (!has || c == null) {
            miniPlayer.visibility = View.GONE
            miniProgress.visibility = View.GONE
            return
        }
        miniPlayer.visibility = View.VISIBLE
        miniProgress.visibility = View.VISIBLE
        miniTitle.text = c.mediaMetadata.title?.toString()?.ifBlank { "مقطع صوتي" } ?: "مقطع صوتي"
        miniPlayPause.text = if (c.isPlaying) "⏸" else "▶"
        updateMiniProgress()
    }

    private fun updateMiniProgress() {
        val c = controller ?: return
        val dur = c.duration
        if (dur > 0 && c.mediaItemCount > 0) {
            val pct = ((c.currentPosition * 100L) / dur).toInt().coerceIn(0, 100)
            miniProgress.progress = pct
        }
    }

    // ---------------- الرابط والجودات ----------------

    private fun handleShare(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND) {
            i.getStringExtra(Intent.EXTRA_TEXT)?.let { urlInput.setText(it) }
        }
    }

    private fun currentUrl(): String =
        Regex("https?://\\S+").find(urlInput.text.toString())?.value ?: ""

    private fun onUrlChanged() {
        onUrlChangedFor(currentUrl())
    }

    private fun onUrlChangedFor(url: String) {
        searchRunnable?.let { ui.removeCallbacks(it) }

        if (url.isEmpty()) {
            fetchGen++
            lastUrl = ""
            curTitle = ""
            previewRow.visibility = View.GONE
            chipsBox.visibility = View.GONE
            btnStart.visibility = View.GONE
            return
        }

        previewRow.visibility = View.VISIBLE
        chipsBox.visibility = View.VISIBLE
        btnStart.visibility = View.VISIBLE
        if (url == lastUrl) return
        lastUrl = url
        curTitle = ""

        val key = "${switchPlaylist.isChecked}|$url"
        val cached = cache[key]
        if (cached != null) {
            applyMeta(cached)
            return
        }

        txtInfo.text = "جاري جلب معلومات الرابط..."
        txtMeta.visibility = View.GONE
        imgThumb.visibility = View.GONE
        setOptions(defaultHeights, false)
        val r = Runnable { fetchFormats(url, switchPlaylist.isChecked, key) }
        searchRunnable = r
        ui.postDelayed(r, 150)
    }

    private fun applyMeta(m: Meta) {
        curTitle = m.title
        txtInfo.text = m.title.ifEmpty { "جاهز للتنزيل" }
        val metaParts = mutableListOf<String>()
        if (m.uploader.isNotEmpty()) metaParts.add(m.uploader)
        if (m.durationSec > 0) metaParts.add(formatDuration(m.durationSec))
        if (metaParts.isNotEmpty()) {
            txtMeta.text = metaParts.joinToString(" • ")
            txtMeta.visibility = View.VISIBLE
        } else {
            txtMeta.visibility = View.GONE
        }
        if (m.thumbnail.isNotEmpty()) {
            loadThumbnail(m.thumbnail)
        } else {
            imgThumb.visibility = View.GONE
        }
        setOptions(if (m.heights.isEmpty()) defaultHeights else m.heights, true)
    }

    private fun loadThumbnail(thumbUrl: String) {
        val hit = thumbCache.get(thumbUrl)
        if (hit != null) {
            imgThumb.setImageBitmap(hit)
            imgThumb.visibility = View.VISIBLE
            return
        }
        thread {
            var bmp: Bitmap? = null
            try {
                val conn = URL(thumbUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 6000
                conn.readTimeout = 6000
                conn.inputStream.use { bmp = BitmapFactory.decodeStream(it) }
            } catch (_: Exception) {
            }
            val result = bmp
            if (result != null) {
                thumbCache.put(thumbUrl, result)
                ui.post {
                    imgThumb.setImageBitmap(result)
                    imgThumb.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun cancelInfoFetch() {
        fetchGen++
        searchRunnable?.let { ui.removeCallbacks(it) }
        thread {
            try {
                YoutubeDL.getInstance().destroyProcessById("info")
            } catch (_: Exception) {
            }
        }
    }

    private fun fetchFormats(url: String, isPlaylist: Boolean, cacheKey: String) {
        cancelInfoFetch()
        val gen = fetchGen
        thread {
            var res: Meta? = null
            try {
                Engine.ensure(application)
                val req = YoutubeDLRequest(url)
                if (isPlaylist) {
                    req.addOption("--flat-playlist")
                    req.addOption("--playlist-end", "1")
                } else {
                    req.addOption("--no-playlist")
                }
                req.addOption("--dump-single-json")
                req.addOption("--no-download")
                req.addOption("--no-warnings")
                req.addOption("--socket-timeout", "10")
                req.addOption("--extractor-retries", "1")
                val resp = YoutubeDL.getInstance().execute(req, "info")
                val json = JSONObject(resp.out)
                val fmtArr = json.optJSONArray("formats")
                val hSet = HashSet<Int>()
                if (fmtArr != null) {
                    for (i in 0 until fmtArr.length()) {
                        val h = fmtArr.optJSONObject(i)?.optInt("height", 0) ?: 0
                        if (h > 0) hSet.add(h)
                    }
                }
                res = Meta(
                    title = json.optString("title", ""),
                    uploader = json.optString("uploader", ""),
                    durationSec = json.optLong("duration", 0L),
                    thumbnail = json.optString("thumbnail", ""),
                    heights = hSet.toList().sortedDescending()
                )
            } catch (_: Exception) {
            }
            val result = res
            ui.post {
                if (gen != fetchGen || url != lastUrl) return@post
                if (result == null) {
                    txtInfo.text = "تعذر جلب التفاصيل، يمكنك التنزيل بالخيارات الأساسية"
                    return@post
                }
                cache[cacheKey] = result
                applyMeta(result)
            }
        }
    }

    private fun setOptions(heights: List<Int>, keep: Boolean) {
        val prev = options.getOrNull(selected)?.value
        val list = ArrayList<Opt>()
        list.add(Opt("أفضل جودة", 0))
        heights.forEach { list.add(Opt("${it}p", it)) }
        list.add(Opt("🎵 صوت MP3", -1))
        list.add(Opt("🎵 صوت M4A", -2))
        options = list
        selected = if (keep && prev != null) {
            val idx = list.indexOfFirst { it.value == prev }
            if (idx >= 0) idx else 0
        } else 0
        renderChips()
    }

    private fun renderChips() {
        chipsBox.removeAllViews()
        var row: LinearLayout? = null
        val selectedBg = ContextCompat.getColor(this, R.color.bg_chip_selected)
        val idleBg = ContextCompat.getColor(this, R.color.bg_chip)
        val idleText = ContextCompat.getColor(this, R.color.text_secondary)
        for (idx in options.indices) {
            if (idx % 2 == 0) {
                val r = LinearLayout(this)
                r.orientation = LinearLayout.HORIZONTAL
                chipsBox.addView(
                    r,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
                row = r
            }
            val on = idx == selected
            val tv = TextView(this)
            tv.text = options[idx].label
            tv.gravity = Gravity.CENTER
            tv.textSize = 14f
            tv.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tv.setTextColor(if (on) Color.WHITE else idleText)
            tv.background = box(if (on) selectedBg else idleBg, 14)
            tv.setOnClickListener {
                selected = idx
                renderChips()
            }
            val lp = LinearLayout.LayoutParams(0, dp(46), 1f)
            lp.setMargins(dp(4), dp(4), dp(4), dp(4))
            row?.addView(tv, lp)
        }
    }

    // ---------------- التنزيل والطابور ----------------

    private fun onStartClicked() {
        val url = currentUrl()
        if (url.isEmpty()) {
            toast("الصق الرابط أولاً")
            return
        }
        val opt = options.getOrNull(selected) ?: return
        // Kill preview fetch immediately so DownloadService gets full CPU and network
        cancelInfoFetch()
        val i = Intent(this, DownloadService::class.java)
            .putExtra("url", url)
            .putExtra("q", opt.value)
            .putExtra("pl", switchPlaylist.isChecked)
            .putExtra("title", curTitle)
        ContextCompat.startForegroundService(this, i)
        toast("انضاف للطابور ✅ يمكنك إغلاق التطبيق")
        urlInput.setText("")
    }

    private fun refreshBar() {
        val qItems = Hub.queueItems
        if (Hub.active || qItems.isNotEmpty()) {
            progressCard.visibility = View.VISIBLE
            progressBar.isIndeterminate = Hub.indeterminate
            if (!Hub.indeterminate) progressBar.progress = Hub.progress
            txtProgress.text = Hub.text
            if (Hub.speedEta.isNotEmpty()) {
                txtSpeedEta.text = Hub.speedEta
                txtSpeedEta.visibility = View.VISIBLE
            } else {
                txtSpeedEta.visibility = View.GONE
            }
            btnClearQueue.visibility = if (qItems.isNotEmpty()) View.VISIBLE else View.GONE
            renderQueue(qItems)
        } else {
            progressCard.visibility = View.GONE
        }
    }

    private fun renderQueue(items: List<JobSummary>) {
        queueBox.removeAllViews()
        if (items.isEmpty()) {
            queueBox.visibility = View.GONE
            return
        }
        queueBox.visibility = View.VISIBLE
        val header = TextView(this).apply {
            text = "في الانتظار (${items.size}):"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        }
        queueBox.addView(header)
        for (job in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val label = TextView(this).apply {
                text = (if (job.playlist) "📋 " else "• ") + job.title
                textSize = 13f
                maxLines = 1
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            }
            row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val rm = Button(this).apply {
                text = "✕"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setTextColor(Color.WHITE)
                background = box(ContextCompat.getColor(this@MainActivity, R.color.accent_danger), 10)
                setOnClickListener {
                    startService(
                        Intent(this@MainActivity, DownloadService::class.java)
                            .putExtra("cmd", "remove")
                            .putExtra("jobId", job.id)
                    )
                }
            }
            row.addView(rm, LinearLayout.LayoutParams(dp(34), dp(30)))
            queueBox.addView(row)
        }
    }

    // ---------------- السجل التفاعلي ----------------

    private fun showHistorySheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_card))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "سجل التنزيلات"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
        }
        topRow.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val clearAll = Button(this).apply {
            text = "مسح الكل"
            textSize = 12f
            setTextColor(Color.WHITE)
            background = box(ContextCompat.getColor(this@MainActivity, R.color.accent_danger), 12)
        }
        topRow.addView(clearAll)
        root.addView(topRow)

        val searchEt = EditText(this).apply {
            hint = "ابحث في السجل..."
            maxLines = 1
            textSize = 14f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            background = box(ContextCompat.getColor(this@MainActivity, R.color.bg_chip), 12)
        }
        val searchLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(10), 0, dp(8)) }
        root.addView(searchEt, searchLp)

        var filterMode = 0 // 0 all, 1 video, 2 audio
        val filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val listHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(listHolder) }

        fun renderItems() {
            listHolder.removeAllViews()
            val q = searchEt.text.toString().trim().lowercase()
            val items = Store.all(this).filter { o ->
                val isAudio = o.optBoolean("a", o.optString("m").startsWith("audio/"))
                val matchType = when (filterMode) {
                    1 -> !isAudio
                    2 -> isAudio
                    else -> true
                }
                val matchText = q.isEmpty() || o.optString("n").lowercase().contains(q)
                matchType && matchText
            }
            if (items.isEmpty()) {
                val empty = TextView(this).apply {
                    text = "لا توجد عناصر مطابقة"
                    gravity = Gravity.CENTER
                    setPadding(0, dp(24), 0, dp(24))
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                }
                listHolder.addView(empty)
                return
            }
            for (o in items) {
                val uriStr = o.optString("u")
                val mime = o.optString("m")
                val name = o.optString("n")
                val size = o.optLong("s", 0L)
                val isAudio = o.optBoolean("a", mime.startsWith("audio/"))

                val itemRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                }
                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val nameTv = TextView(this).apply {
                    text = (if (isAudio) "🎵 " else "🎬 ") + name
                    textSize = 14f
                    maxLines = 1
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                }
                val subTv = TextView(this).apply {
                    text = if (size > 0L) formatSize(size) else mime
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                }
                infoCol.addView(nameTv)
                infoCol.addView(subTv)
                infoCol.setOnClickListener {
                    openHistoryItem(o)
                }
                itemRow.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                val shareBtn = Button(this).apply {
                    text = "مشاركة"
                    textSize = 11f
                    minWidth = 0
                    minimumWidth = 0
                    setTextColor(Color.WHITE)
                    background = box(ContextCompat.getColor(this@MainActivity, R.color.accent_primary), 10)
                    setOnClickListener {
                        val send = Intent(Intent.ACTION_SEND)
                            .setType(mime.ifBlank { "*/*" })
                            .putExtra(Intent.EXTRA_STREAM, Uri.parse(uriStr))
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try {
                            startActivity(Intent.createChooser(send, "مشاركة الملف"))
                        } catch (_: Exception) {
                            toast("تعذرت المشاركة")
                        }
                    }
                }
                val delBtn = Button(this).apply {
                    text = "✕"
                    textSize = 11f
                    minWidth = 0
                    minimumWidth = 0
                    setTextColor(Color.WHITE)
                    background = box(ContextCompat.getColor(this@MainActivity, R.color.accent_danger), 10)
                    setOnClickListener {
                        Store.remove(this@MainActivity, uriStr)
                        renderItems()
                    }
                }
                itemRow.addView(shareBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                    setMargins(dp(4), 0, dp(4), 0)
                })
                itemRow.addView(delBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
                listHolder.addView(itemRow)
            }
        }

        val labels = listOf("الكل", "فيديو", "صوت")
        labels.forEachIndexed { idx, label ->
            val b = Button(this).apply {
                text = label
                textSize = 12f
                setTextColor(Color.WHITE)
                background = box(ContextCompat.getColor(this@MainActivity, R.color.accent_slate), 10)
                setOnClickListener {
                    filterMode = idx
                    renderItems()
                }
            }
            filterRow.addView(b, LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                setMargins(dp(2), 0, dp(2), dp(8))
            })
        }
        root.addView(filterRow)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(340)))

        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                renderItems()
            }
        })
        clearAll.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("مسح السجل بالكامل؟")
                .setMessage("سيتم مسح قائمة السجل فقط دون حذف الملفات من الجهاز.")
                .setPositiveButton("مسح") { _, _ ->
                    Store.clear(this)
                    renderItems()
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }

        renderItems()
        sheet.setContentView(root)
        sheet.show()
    }

    private fun openHistoryItem(o: JSONObject) {
        val uri = Uri.parse(o.optString("u"))
        val mime = o.optString("m")
        val name = o.optString("n")
        val exists = try {
            contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: Exception) {
            false
        }
        if (!exists) {
            toast("الملف غير موجود على الجهاز (ربما نُقل أو حُذف)")
            return
        }
        if (mime.startsWith("video/")) {
            startActivity(
                Intent(this, VideoPlayerActivity::class.java)
                    .putExtra("uri", uri.toString())
                    .putExtra("title", name)
            )
            return
        }
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (_: Exception) {
            toast("ما لقيت تطبيق يفتح الملف")
        }
    }

    private fun formatDuration(sec: Long): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) "%.1f MB".format(mb) else "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
