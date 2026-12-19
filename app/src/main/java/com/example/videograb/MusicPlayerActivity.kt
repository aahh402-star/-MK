package com.example.videograb

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.BaseColumns
import android.provider.MediaStore
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class MusicPlayerActivity : AppCompatActivity() {

    data class MediaEntry(
        val id: Long,
        val title: String,
        val artist: String,
        val uri: Uri,
        val durationMs: Long,
        val sizeBytes: Long,
        val dateAddedSec: Long,
        val albumArtUri: Uri?,
        val mimeType: String,
        val isAudio: Boolean
    )

    private lateinit var txtHeader: TextView
    private lateinit var txtSongTitle: TextView
    private lateinit var txtStatusBadges: TextView
    private lateinit var txtTime: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: Button
    private lateinit var btnSeekBack: Button
    private lateinit var btnSeekForward: Button
    private lateinit var btnPlayMode: Button
    private lateinit var btnSpeed: Button
    private lateinit var btnBoost: Button
    private lateinit var btnEq: Button
    private lateinit var btnSleepTimer: Button
    private lateinit var tabMusic: Button
    private lateinit var tabVideos: Button
    private lateinit var tabPlaylists: Button
    private lateinit var searchInput: EditText
    private lateinit var listView: ListView

    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    // 1 = الموسيقى، 2 = الفيديوات، 3 = قوائم التشغيل، 4 = داخل قائمة
    private var mode = 1
    private var sortMode = 0 // 0: الاسم، 1: الأحدث، 2: الأطول، 3: الأكبر حجماً
    private var curPlaylist = ""
    private var allMusic = listOf<MediaEntry>()
    private var allVideos = listOf<MediaEntry>()
    private var shownMedia = listOf<MediaEntry>()
    private var shownPlaylists = listOf<String>()
    private var playlistMap = LinkedHashMap<String, MutableList<String>>()
    private val customNames = HashMap<String, String>()

    private var speedVal = 1.0f
    private var pitchVal = 1.0f
    private var boostMb = 0
    private var enhancer: LoudnessEnhancer? = null
    private var eqPreset = 0
    private var equalizer: Equalizer? = null

    private var sleepDeadlineMs = 0L
    private var pendingAction: (() -> Unit)? = null

    private val io = Executors.newSingleThreadExecutor()
    private val thumbExecutor = Executors.newFixedThreadPool(3)
    private val thumbCache = LruCache<String, Bitmap>(60)
    private val handler = Handler(Looper.getMainLooper())
    private var dragging = false

    private val prefs by lazy { getSharedPreferences("music_lib", MODE_PRIVATE) }

    private val securityLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val act = pendingAction
        pendingAction = null
        if (result.resultCode == Activity.RESULT_OK && act != null) {
            act.invoke()
        } else {
            toast("تم إلغاء الإذن")
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            updateUi()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_music_player)

        txtHeader = findViewById(R.id.txtHeader)
        txtSongTitle = findViewById(R.id.txtSongTitle)
        txtStatusBadges = findViewById(R.id.txtStatusBadges)
        txtTime = findViewById(R.id.txtTime)
        seekBar = findViewById(R.id.seekBar)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnSeekBack = findViewById(R.id.btnSeekBack)
        btnSeekForward = findViewById(R.id.btnSeekForward)
        btnPlayMode = findViewById(R.id.btnPlayMode)
        btnSpeed = findViewById(R.id.btnSpeed)
        btnBoost = findViewById(R.id.btnBoost)
        btnEq = findViewById(R.id.btnEq)
        btnSleepTimer = findViewById(R.id.btnSleepTimer)
        tabMusic = findViewById(R.id.tabMusic)
        tabVideos = findViewById(R.id.tabVideos)
        tabPlaylists = findViewById(R.id.tabPlaylists)
        searchInput = findViewById(R.id.searchInput)
        listView = findViewById(R.id.songListView)

        sortMode = prefs.getInt("sort_mode", 0).coerceIn(0, 3)
        loadCachedPrefs()

        if (!hasPermission()) {
            ActivityCompat.requestPermissions(this, neededPermissions(), 100)
        }

        findViewById<Button>(R.id.btnBackNav).setOnClickListener {
            if (mode == 4) showPlaylists() else finish()
        }
        findViewById<Button>(R.id.btnSort).setOnClickListener { showSortDialog() }
        tabMusic.setOnClickListener { showMusic() }
        tabVideos.setOnClickListener { showVideos() }
        tabPlaylists.setOnClickListener { showPlaylists() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                applyFilterAndRender()
            }
        })

        listView.setOnItemClickListener { _, _, pos, _ -> onItemClick(pos) }
        listView.setOnItemLongClickListener { _, _, pos, _ ->
            onItemOptions(pos)
            true
        }

        findViewById<Button>(R.id.btnPrev).setOnClickListener {
            controller?.seekToPreviousMediaItem()
        }
        btnSeekBack.setOnClickListener {
            controller?.let { c ->
                c.seekTo((c.currentPosition - 10_000L).coerceAtLeast(0L))
            }
        }
        btnPlayPause.setOnClickListener {
            controller?.let { c ->
                if (c.mediaItemCount == 0 && allMusic.isNotEmpty()) {
                    shownMedia = sortEntries(allMusic)
                    playFrom(0, restoreSaved = true)
                } else if (c.isPlaying) {
                    c.pause()
                } else {
                    c.play()
                }
            }
        }
        btnSeekForward.setOnClickListener {
            controller?.let { c ->
                val maxDur = if (c.duration > 0) c.duration else Long.MAX_VALUE
                c.seekTo((c.currentPosition + 10_000L).coerceAtMost(maxDur))
            }
        }
        findViewById<Button>(R.id.btnNext).setOnClickListener {
            controller?.seekToNextMediaItem()
        }

        btnPlayMode.setOnClickListener { showPlayModeDialog() }
        btnSpeed.setOnClickListener { showSpeedPitchDialog() }
        btnBoost.setOnClickListener { showBoostDialog() }
        btnEq.setOnClickListener { showEqualizerDialog() }
        btnSleepTimer.setOnClickListener { showSleepTimerDialog() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) txtTime.text = "${fmt(p.toLong())} / ${fmt(seekBar.max.toLong())}"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                dragging = true
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                controller?.seekTo(seekBar.progress.toLong())
                dragging = false
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (mode == 4) {
                    showPlaylists()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        showMusic()
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                controller = future.get()
                controller?.addListener(playerListener)
                updateUi()
            } catch (_: Exception) {
                toast("تعذر الاتصال بالمشغل")
            }
        }, ContextCompat.getMainExecutor(this))
        handler.post(ticker)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controller = null
        controllerFuture = null
        super.onStop()
    }

    override fun onDestroy() {
        try {
            enhancer?.release()
        } catch (_: Exception) {
        }
        try {
            equalizer?.release()
        } catch (_: Exception) {
        }
        io.shutdown()
        thumbExecutor.shutdown()
        super.onDestroy()
    }

    // ---------------- الصلاحيات ----------------

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun hasPermission(): Boolean = neededPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkPermission(): Boolean {
        if (hasPermission()) return true
        ActivityCompat.requestPermissions(this, neededPermissions(), 100)
        toast("اسمح بالوصول للملفات ثم أعد فتح القسم")
        return false
    }

    // ---------------- التخزين المؤقت في الذاكرة ----------------

    private fun loadCachedPrefs() {
        customNames.clear()
        val namesJson = JSONObject(prefs.getString("names", "{}") ?: "{}")
        val nKeys = namesJson.keys()
        while (nKeys.hasNext()) {
            val k = nKeys.next()
            customNames[k] = namesJson.getString(k)
        }

        playlistMap = LinkedHashMap()
        val plJson = JSONObject(prefs.getString("playlists", "{}") ?: "{}")
        val pKeys = plJson.keys()
        while (pKeys.hasNext()) {
            val k = pKeys.next()
            val a = plJson.getJSONArray(k)
            val l = mutableListOf<String>()
            for (i in 0 until a.length()) l.add(a.getString(i))
            playlistMap[k] = l
        }
    }

    private fun savePlaylists() {
        val o = JSONObject()
        playlistMap.forEach { (k, v) -> o.put(k, JSONArray(v)) }
        prefs.edit().putString("playlists", o.toString()).apply()
    }

    private fun displayName(item: MediaEntry): String =
        customNames[item.uri.toString()] ?: item.title

    private fun saveCustomName(item: MediaEntry, newName: String) {
        customNames[item.uri.toString()] = newName
        val o = JSONObject()
        customNames.forEach { (k, v) -> o.put(k, v) }
        prefs.edit().putString("names", o.toString()).apply()
    }

    // ---------------- الشاشات والتحميل بالخلفية ----------------

    private fun highlightTabs() {
        val active = ContextCompat.getColor(this, R.color.accent_primary)
        val idle = ContextCompat.getColor(this, R.color.bg_surface_subtle)
        val idleTxt = ContextCompat.getColor(this, R.color.text_primary)
        listOf(
            tabMusic to (mode == 1),
            tabVideos to (mode == 2),
            tabPlaylists to (mode == 3 || mode == 4)
        ).forEach { (btn, on) ->
            btn.setBackgroundColor(if (on) active else idle)
            btn.setTextColor(if (on) 0xFFFFFFFF.toInt() else idleTxt)
        }
    }

    private fun showMusic() {
        mode = 1
        highlightTabs()
        if (!checkPermission()) return
        txtHeader.text = "🎵 جاري تحميل الصوتيات..."
        io.execute {
            val loaded = queryAudio()
            runOnUiThread {
                allMusic = loaded
                if (mode == 1) applyFilterAndRender()
            }
        }
    }

    private fun showVideos() {
        mode = 2
        highlightTabs()
        if (!checkPermission()) return
        txtHeader.text = "🎬 جاري تحميل الفيديوات..."
        io.execute {
            val loaded = queryVideos()
            runOnUiThread {
                allVideos = loaded
                if (mode == 2) applyFilterAndRender()
            }
        }
    }

    private fun showPlaylists() {
        mode = 3
        highlightTabs()
        applyFilterAndRender()
    }

    private fun showPlaylist(name: String) {
        mode = 4
        curPlaylist = name
        highlightTabs()
        if (!checkPermission()) return
        if (allMusic.isEmpty()) {
            io.execute {
                val loaded = queryAudio()
                runOnUiThread {
                    allMusic = loaded
                    if (mode == 4) applyFilterAndRender()
                }
            }
        } else {
            applyFilterAndRender()
        }
    }

    private fun sortEntries(list: List<MediaEntry>): List<MediaEntry> = when (sortMode) {
        1 -> list.sortedByDescending { it.dateAddedSec }
        2 -> list.sortedByDescending { it.durationMs }
        3 -> list.sortedByDescending { it.sizeBytes }
        else -> list.sortedBy { displayName(it).lowercase() }
    }

    private fun applyFilterAndRender() {
        val q = searchInput.text.toString().trim().lowercase()
        when (mode) {
            1 -> {
                val filtered = allMusic.filter {
                    q.isEmpty() ||
                        displayName(it).lowercase().contains(q) ||
                        it.artist.lowercase().contains(q)
                }
                shownMedia = sortEntries(filtered)
                txtHeader.text = "🎵 الموسيقى (${shownMedia.size})"
                listView.adapter = MediaAdapter(shownMedia)
            }
            2 -> {
                val filtered = allVideos.filter {
                    q.isEmpty() || displayName(it).lowercase().contains(q)
                }
                shownMedia = sortEntries(filtered)
                txtHeader.text = "🎬 الفيديوات (${shownMedia.size})"
                listView.adapter = MediaAdapter(shownMedia)
            }
            3 -> {
                shownPlaylists = playlistMap.keys.filter { q.isEmpty() || it.lowercase().contains(q) }
                txtHeader.text = "📋 قوائم التشغيل (${shownPlaylists.size})"
                listView.adapter = PlaylistAdapter(shownPlaylists)
            }
            4 -> {
                val uris = playlistMap[curPlaylist] ?: mutableListOf()
                val raw = uris.mapNotNull { u -> allMusic.find { it.uri.toString() == u } }
                shownMedia = sortEntries(
                    raw.filter { q.isEmpty() || displayName(it).lowercase().contains(q) }
                )
                txtHeader.text = "📋 $curPlaylist (${shownMedia.size})"
                listView.adapter = MediaAdapter(shownMedia)
            }
        }
    }

    private fun loadVideoThumbAsync(uri: Uri, target: ImageView) {
        val key = uri.toString()
        target.tag = key
        val cached = thumbCache.get(key)
        if (cached != null) {
            target.setImageBitmap(cached)
            return
        }
        target.setImageResource(android.R.drawable.ic_media_play)
        thumbExecutor.execute {
            val bmp = try {
                contentResolver.loadThumbnail(uri, Size(160, 160), null)
            } catch (_: Exception) {
                null
            }
            if (bmp != null) {
                thumbCache.put(key, bmp)
                runOnUiThread {
                    if (target.tag == key) {
                        target.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private inner class MediaAdapter(private val items: List<MediaEntry>) : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MusicPlayerActivity)
                .inflate(R.layout.item_media_row, parent, false)
            val entry = items[position]
            val root = view.findViewById<LinearLayout>(R.id.rowRoot)
            val icon = view.findViewById<ImageView>(R.id.rowIcon)
            val title = view.findViewById<TextView>(R.id.rowTitle)
            val sub = view.findViewById<TextView>(R.id.rowSubtitle)
            val menu = view.findViewById<TextView>(R.id.rowMenu)

            val playingUri = controller?.currentMediaItem?.localConfiguration?.uri?.toString()
            val isCurrent = playingUri != null && playingUri == entry.uri.toString()
            root.setBackgroundColor(
                ContextCompat.getColor(
                    this@MusicPlayerActivity,
                    if (isCurrent) R.color.bg_row_active else R.color.bg_card
                )
            )

            title.text = displayName(entry)
            val parts = mutableListOf<String>()
            if (entry.artist.isNotEmpty() && entry.artist != "<unknown>") parts.add(entry.artist)
            if (entry.durationMs > 0) parts.add(fmt(entry.durationMs))
            if (entry.sizeBytes > 0) parts.add(formatSize(entry.sizeBytes))
            sub.text = parts.joinToString(" • ").ifEmpty { if (entry.isAudio) "صوت" else "فيديو" }

            if (entry.isAudio) {
                icon.tag = null
                icon.setImageResource(android.R.drawable.ic_lock_silent_mode_off)
            } else {
                loadVideoThumbAsync(entry.uri, icon)
            }
            menu.setOnClickListener { onItemOptions(position) }
            return view
        }
    }

    private inner class PlaylistAdapter(private val names: List<String>) : BaseAdapter() {
        override fun getCount(): Int = names.size + 1
        override fun getItem(position: Int): Any =
            if (position < names.size) names[position] else "NEW"
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MusicPlayerActivity)
                .inflate(R.layout.item_media_row, parent, false)
            val icon = view.findViewById<ImageView>(R.id.rowIcon)
            val title = view.findViewById<TextView>(R.id.rowTitle)
            val sub = view.findViewById<TextView>(R.id.rowSubtitle)
            val menu = view.findViewById<TextView>(R.id.rowMenu)
            icon.tag = null
            if (position == names.size) {
                icon.setImageResource(android.R.drawable.ic_input_add)
                title.text = "إنشاء قائمة تشغيل جديدة"
                sub.text = "اجمع مقاطعك الصوتية المفضلة"
                menu.visibility = View.INVISIBLE
            } else {
                val n = names[position]
                val count = playlistMap[n]?.size ?: 0
                icon.setImageResource(android.R.drawable.ic_menu_sort_by_size)
                title.text = n
                sub.text = "$count مقطع"
                menu.visibility = View.VISIBLE
                menu.setOnClickListener { onItemOptions(position) }
            }
            return view
        }
    }

    // ---------------- النقر والقوائم ----------------

    private fun onItemClick(pos: Int) {
        when (mode) {
            1, 4 -> playFrom(pos, restoreSaved = false)
            2 -> openVideoInApp(shownMedia[pos])
            3 -> {
                if (pos == shownPlaylists.size) {
                    askText("اسم القائمة الجديدة", "") { n ->
                        if (createPlaylist(n) != null) applyFilterAndRender()
                    }
                } else {
                    showPlaylist(shownPlaylists[pos])
                }
            }
        }
    }

    private fun onItemOptions(pos: Int) {
        if (mode == 3) {
            if (pos >= shownPlaylists.size) return
            val name = shownPlaylists[pos]
            AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(arrayOf("✏️ إعادة تسمية القائمة", "🗑 حذف القائمة")) { _, i ->
                    if (i == 0) renamePlaylist(name) else deletePlaylist(name)
                }
                .show()
            return
        }

        val item = shownMedia.getOrNull(pos) ?: return
        if (!item.isAudio) {
            AlertDialog.Builder(this)
                .setTitle(displayName(item))
                .setItems(
                    arrayOf(
                        "▶ تشغيل داخل التطبيق",
                        "📺 فتح بمشغل خارجي",
                        "✏️ إعادة التسمية",
                        "📤 مشاركة",
                        "ℹ️ تفاصيل الملف",
                        "🗑 حذف من الجهاز"
                    )
                ) { _, i ->
                    when (i) {
                        0 -> openVideoInApp(item)
                        1 -> openExternal(item)
                        2 -> showRenameDialog(item)
                        3 -> shareEntry(item)
                        4 -> showDetails(item)
                        5 -> confirmDeleteFromDevice(item)
                    }
                }
                .show()
            return
        }

        val actions = mutableListOf(
            "▶ تشغيل الآن",
            "⏭ تشغيل تالي في الطابور",
            "➕ إضافة لآخر طابور التشغيل",
            "✏️ تعديل الاسم (داخلي أو على الجهاز)",
            "✂️ قص المقطع الصوتي (Trim)",
            "🔄 تحويل الصيغة (MP3 / M4A / WAV)",
            if (mode == 4) "➖ إزالة من هذه القائمة" else "📋 إضافة إلى قائمة تشغيل",
            "📤 مشاركة الملف الصوتي",
            "ℹ️ تفاصيل الملف",
            "🗑 حذف الملف نهائياً من الجهاز"
        )
        AlertDialog.Builder(this)
            .setTitle(displayName(item))
            .setItems(actions.toTypedArray()) { _, i ->
                when (i) {
                    0 -> playFrom(pos, restoreSaved = false)
                    1 -> queueNext(item)
                    2 -> queueAppend(item)
                    3 -> showRenameDialog(item)
                    4 -> showTrimDialog(item)
                    5 -> showConvertDialog(item)
                    6 -> {
                        if (mode == 4) removeFromPlaylist(curPlaylist, item)
                        else addToPlaylistDialog(item)
                    }
                    7 -> shareEntry(item)
                    8 -> showDetails(item)
                    9 -> confirmDeleteFromDevice(item)
                }
            }
            .show()
    }

    // ---------------- أوامر الصوت المتقدمة ----------------

    private fun toMediaItem(e: MediaEntry): MediaItem {
        val md = MediaMetadata.Builder()
            .setTitle(displayName(e))
            .setArtist(e.artist.takeIf { it.isNotEmpty() && it != "<unknown>" })
            .setArtworkUri(e.albumArtUri)
            .build()
        return MediaItem.Builder()
            .setUri(e.uri)
            .setMediaMetadata(md)
            .build()
    }

    private fun playFrom(index: Int, restoreSaved: Boolean) {
        val c = controller
        if (c == null) {
            toast("المشغل يتجهز، حاول مجدداً")
            return
        }
        val items = shownMedia.map { toMediaItem(it) }
        var targetIdx = index
        var startPos = 0L
        if (restoreSaved) {
            val sp = getSharedPreferences("playback_state", MODE_PRIVATE)
            val savedUri = sp.getString("last_uri", "") ?: ""
            val found = shownMedia.indexOfFirst { it.uri.toString() == savedUri }
            if (found >= 0) {
                targetIdx = found
                startPos = sp.getLong("last_pos", 0L)
            }
        }
        c.setMediaItems(items, targetIdx, startPos)
        c.playbackParameters = PlaybackParameters(speedVal, pitchVal)
        c.prepare()
        c.play()
        applyFilterAndRender()
    }

    private fun queueNext(item: MediaEntry) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) {
            c.setMediaItem(toMediaItem(item))
            c.prepare()
            c.play()
        } else {
            val insertIdx = (c.currentMediaItemIndex + 1).coerceAtMost(c.mediaItemCount)
            c.addMediaItem(insertIdx, toMediaItem(item))
            toast("سيُشغّل تالياً: ${displayName(item)}")
        }
    }

    private fun queueAppend(item: MediaEntry) {
        val c = controller ?: return
        c.addMediaItem(toMediaItem(item))
        if (c.mediaItemCount == 1) {
            c.prepare()
            c.play()
        }
        toast("انضاف إلى طابور التشغيل")
    }

    private fun currentPlayModeIndex(c: Player?): Int {
        if (c == null) return 0
        return when {
            c.shuffleModeEnabled && c.repeatMode == Player.REPEAT_MODE_ALL -> 4
            c.shuffleModeEnabled -> 3
            c.repeatMode == Player.REPEAT_MODE_ONE -> 2
            c.repeatMode == Player.REPEAT_MODE_ALL -> 1
            else -> 0
        }
    }

    private fun showPlayModeDialog() {
        val c = controller ?: return
        val options = arrayOf(
            "▶ تشغيل متسلسل (بدون تكرار)",
            "🔁 تكرار الكل",
            "🔂 تكرار المقطع الحالي",
            "🔀 تشغيل عشوائي",
            "🔀 عشوائي مع تكرار الكل"
        )
        AlertDialog.Builder(this)
            .setTitle("نوع التشغيل")
            .setSingleChoiceItems(options, currentPlayModeIndex(c)) { dlg, which ->
                when (which) {
                    0 -> {
                        c.shuffleModeEnabled = false
                        c.repeatMode = Player.REPEAT_MODE_OFF
                    }
                    1 -> {
                        c.shuffleModeEnabled = false
                        c.repeatMode = Player.REPEAT_MODE_ALL
                    }
                    2 -> {
                        c.shuffleModeEnabled = false
                        c.repeatMode = Player.REPEAT_MODE_ONE
                    }
                    3 -> {
                        c.shuffleModeEnabled = true
                        c.repeatMode = Player.REPEAT_MODE_OFF
                    }
                    4 -> {
                        c.shuffleModeEnabled = true
                        c.repeatMode = Player.REPEAT_MODE_ALL
                    }
                }
                dlg.dismiss()
                updateUi()
            }
            .show()
    }

    private fun showSpeedPitchDialog() {
        val presets = arrayOf(
            "0.5x بطيء جداً" to (0.5f to 1.0f),
            "0.75x بطيء" to (0.75f to 1.0f),
            "1.0x عادي" to (1.0f to 1.0f),
            "1.25x أسرع قليلاً" to (1.25f to 1.0f),
            "1.5x سريع" to (1.5f to 1.0f),
            "1.75x سريع جداً" to (1.75f to 1.0f),
            "2.0x مضاعف" to (2.0f to 1.0f),
            "1.0x نبرة عميقة" to (1.0f to 0.85f),
            "1.0x نبرة مرتفعة" to (1.0f to 1.15f)
        )
        AlertDialog.Builder(this)
            .setTitle("السرعة ونبرة الصوت")
            .setItems(presets.map { it.first }.toTypedArray()) { _, i ->
                speedVal = presets[i].second.first
                pitchVal = presets[i].second.second
                controller?.playbackParameters = PlaybackParameters(speedVal, pitchVal)
                btnSpeed.text = "⚡ ${speedVal}x"
            }
            .show()
    }

    private fun showBoostDialog() {
        val levels = arrayOf(
            "بدون تضخيم (0 dB)" to 0,
            "تضخيم خفيف (+4 dB)" to 400,
            "تضخيم متوسط (+8 dB)" to 800,
            "تضخيم عالٍ (+12 dB)" to 1200
        )
        AlertDialog.Builder(this)
            .setTitle("تضخيم مستوى الصوت")
            .setItems(levels.map { it.first }.toTypedArray()) { _, i ->
                boostMb = levels[i].second
                try {
                    if (enhancer == null) {
                        enhancer = LoudnessEnhancer(0)
                    }
                    enhancer?.setTargetGain(boostMb)
                    enhancer?.enabled = boostMb > 0
                    btnBoost.text = if (boostMb > 0) "🔊 +${boostMb / 100}dB" else "🔊 تضخيم"
                } catch (_: Exception) {
                    toast("الجهاز لا يدعم تضخيم الجلسة العامة")
                }
            }
            .show()
    }

    private fun showEqualizerDialog() {
        val labels = arrayOf("عادي", "بيس قوي", "صوت واضح", "روك", "بودكاست")
        AlertDialog.Builder(this)
            .setTitle("معادل الصوت (Equalizer)")
            .setSingleChoiceItems(labels, eqPreset) { dlg, which ->
                eqPreset = which
                try {
                    if (equalizer == null) {
                        equalizer = Equalizer(0, 0)
                    }
                    val eq = equalizer ?: return@setSingleChoiceItems
                    val range = eq.bandLevelRange
                    val minL = range[0].toInt()
                    val maxL = range[1].toInt()
                    val bands = eq.numberOfBands.toInt()
                    for (b in 0 until bands) {
                        val ratio = b.toFloat() / (bands - 1).coerceAtLeast(1)
                        val level = when (which) {
                            1 -> if (ratio < 0.35f) (maxL * 0.7f).toInt() else 0 // بيس قوي
                            2 -> if (ratio > 0.45f) (maxL * 0.6f).toInt() else (minL * 0.1f).toInt() // صوت واضح
                            3 -> if (ratio < 0.25f || ratio > 0.75f) (maxL * 0.55f).toInt() else (minL * 0.15f).toInt() // روك
                            4 -> if (ratio in 0.25f..0.75f) (maxL * 0.55f).toInt() else (minL * 0.25f).toInt() // بودكاست
                            else -> 0
                        }
                        eq.setBandLevel(b.toShort(), level.coerceIn(minL, maxL).toShort())
                    }
                    eq.enabled = which != 0
                    btnEq.text = if (which == 0) "🎚 المعادل" else "🎚 ${labels[which]}"
                } catch (_: Exception) {
                    toast("الجهاز لا يدعم المعادل العام")
                }
                dlg.dismiss()
            }
            .show()
    }

    private fun showSleepTimerDialog() {
        val mins = arrayOf(0, 5, 15, 30, 45, 60)
        val labels = mins.map { if (it == 0) "إيقاف المؤقت" else "بعد $it دقيقة" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("مؤقت النوم التلقائي")
            .setItems(labels) { _, i ->
                val m = mins[i]
                sleepDeadlineMs = if (m == 0) 0L else System.currentTimeMillis() + m * 60_000L
                updateBadges()
            }
            .show()
    }

    // ---------------- تعديل الاسم، القص، التحويل، والحذف الفعلي ----------------

    private fun showRenameDialog(item: MediaEntry) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val et = EditText(this).apply {
            setText(displayName(item))
            setSelection(text.length)
        }
        layout.addView(et)

        AlertDialog.Builder(this)
            .setTitle("تعديل اسم الملف")
            .setView(layout)
            .setPositiveButton("حفظ داخل التطبيق") { _, _ ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) {
                    saveCustomName(item, t)
                    applyFilterAndRender()
                }
            }
            .setNeutralButton("تغيير الاسم على الجهاز") { _, _ ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) renameOnDevice(item, t)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun renameOnDevice(item: MediaEntry, newTitle: String) {
        val ext = when {
            item.mimeType.contains("mpeg") -> "mp3"
            item.mimeType.contains("mp4") && item.isAudio -> "m4a"
            item.mimeType.contains("wav") -> "wav"
            item.isAudio -> "m4a"
            else -> "mp4"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.TITLE, newTitle)
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$newTitle.$ext")
        }
        try {
            contentResolver.update(item.uri, values, null, null)
            saveCustomName(item, newTitle)
            toast("تم تحديث الاسم على الجهاز ✅")
            if (mode == 2) showVideos() else showMusic()
        } catch (sec: SecurityException) {
            if (Build.VERSION.SDK_INT >= 29 && sec is RecoverableSecurityException) {
                pendingAction = { renameOnDevice(item, newTitle) }
                securityLauncher.launch(
                    IntentSenderRequest.Builder(sec.userAction.actionIntent.intentSender).build()
                )
            } else {
                saveCustomName(item, newTitle)
                applyFilterAndRender()
                toast("تم حفظ الاسم داخل المكتبة")
            }
        } catch (_: Exception) {
            saveCustomName(item, newTitle)
            applyFilterAndRender()
            toast("تم حفظ الاسم داخل المكتبة")
        }
    }

    private fun showTrimDialog(item: MediaEntry) {
        val totalSec = (item.durationMs / 1000L).coerceAtLeast(1L)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val startEt = EditText(this).apply {
            hint = "بداية القص بالثواني (مثلاً 0)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("0")
        }
        val endEt = EditText(this).apply {
            hint = "نهاية القص بالثواني (المدة الكلية $totalSec)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(minOf(30L, totalSec).toString())
        }
        box.addView(startEt)
        box.addView(endEt)

        AlertDialog.Builder(this)
            .setTitle("قص المقطع الصوتي")
            .setMessage("سيُحفظ المقطع المقصوص كملف جديد في Download/VideoGrab دون المساس بالأصل.")
            .setView(box)
            .setPositiveButton("قص وحفظ") { _, _ ->
                val s = startEt.text.toString().toLongOrNull() ?: 0L
                val e = endEt.text.toString().toLongOrNull() ?: 0L
                if (e <= s) {
                    toast("تأكد أن ثانية النهاية أكبر من البداية")
                } else {
                    runFfmpegAudioEdit(item, "m4a", s, e - s, "_cut")
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showConvertDialog(item: MediaEntry) {
        val formats = arrayOf("MP3", "M4A", "WAV")
        AlertDialog.Builder(this)
            .setTitle("تحويل صيغة الصوت")
            .setItems(formats) { _, i ->
                val targetExt = formats[i].lowercase()
                runFfmpegAudioEdit(item, targetExt, null, null, "_conv")
            }
            .show()
    }

    private fun runFfmpegAudioEdit(
        item: MediaEntry,
        targetExt: String,
        startSec: Long?,
        durSec: Long?,
        suffix: String
    ) {
        toast("جاري معالجة الملف الصوتي...")
        thread {
            val work = File(cacheDir, "audio_edit_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                Engine.ensure(application)
                val bin = Engine.findFfmpegBinary(this)
                    ?: throw IllegalStateException("محرك FFmpeg غير متاح على هذا الجهاز")
                val inFile = File(work, "input.audio")
                contentResolver.openInputStream(item.uri)?.use { input ->
                    inFile.outputStream().use { output -> input.copyTo(output, 128 * 1024) }
                } ?: throw IllegalStateException("تعذرت قراءة الملف الأصلي")

                val safeBase = displayName(item)
                    .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    .take(50)
                    .ifBlank { "audio" }
                val outName = "$safeBase$suffix.$targetExt"
                val outFile = File(work, outName)

                val cmd = mutableListOf(bin.absolutePath, "-y")
                if (startSec != null) {
                    cmd.add("-ss")
                    cmd.add(startSec.toString())
                }
                cmd.add("-i")
                cmd.add(inFile.absolutePath)
                if (durSec != null) {
                    cmd.add("-t")
                    cmd.add(durSec.toString())
                }
                cmd.add("-vn")
                when (targetExt) {
                    "mp3" -> {
                        cmd.add("-c:a")
                        cmd.add("libmp3lame")
                        cmd.add("-q:a")
                        cmd.add("2")
                    }
                    "wav" -> {
                        cmd.add("-c:a")
                        cmd.add("pcm_s16le")
                    }
                    else -> {
                        cmd.add("-c:a")
                        cmd.add("aac")
                        cmd.add("-b:a")
                        cmd.add("192k")
                    }
                }
                cmd.add(outFile.absolutePath)

                val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                proc.inputStream.bufferedReader().readText()
                val code = proc.waitFor()
                if (code != 0 || !outFile.exists() || outFile.length() == 0L) {
                    throw IllegalStateException("فشلت المعالجة (رمز $code)")
                }

                val mime = when (targetExt) {
                    "mp3" -> "audio/mpeg"
                    "wav" -> "audio/wav"
                    else -> "audio/mp4"
                }
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, outName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/VideoGrab")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val dest = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("تعذر إنشاء الملف الناتج")
                contentResolver.openOutputStream(dest)?.use { output ->
                    outFile.inputStream().use { input -> input.copyTo(output, 128 * 1024) }
                }
                contentResolver.update(
                    dest,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                    null,
                    null
                )
                Store.add(this, outFile.nameWithoutExtension, dest.toString(), mime, outFile.length(), true)
                runOnUiThread {
                    toast("تم الحفظ: $outName ✅")
                    showMusic()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast(e.message ?: "تعذرت معالجة الصوت")
                }
            } finally {
                work.deleteRecursively()
            }
        }
    }

    private fun confirmDeleteFromDevice(item: MediaEntry) {
        AlertDialog.Builder(this)
            .setTitle("حذف نهائي من الجهاز؟")
            .setMessage("سيُحذف \"${displayName(item)}\" من ذاكرة الجهاز.")
            .setPositiveButton("حذف") { _, _ -> performDeviceDelete(item) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun performDeviceDelete(item: MediaEntry) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val pi = MediaStore.createDeleteRequest(contentResolver, listOf(item.uri))
                pendingAction = {
                    cleanupDeletedEntry(item)
                }
                securityLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                return
            } catch (_: Exception) {
            }
        }
        try {
            contentResolver.delete(item.uri, null, null)
            cleanupDeletedEntry(item)
        } catch (sec: SecurityException) {
            if (Build.VERSION.SDK_INT >= 29 && sec is RecoverableSecurityException) {
                pendingAction = { performDeviceDelete(item) }
                securityLauncher.launch(
                    IntentSenderRequest.Builder(sec.userAction.actionIntent.intentSender).build()
                )
            } else {
                toast("تعذر حذف الملف")
            }
        } catch (_: Exception) {
            toast("تعذر حذف الملف")
        }
    }

    private fun cleanupDeletedEntry(item: MediaEntry) {
        val u = item.uri.toString()
        Store.remove(this, u)
        customNames.remove(u)
        playlistMap.values.forEach { it.remove(u) }
        savePlaylists()
        toast("تم حذف الملف ✅")
        if (mode == 2) showVideos() else showMusic()
    }

    private fun shareEntry(item: MediaEntry) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(item.mimeType.ifBlank { if (item.isAudio) "audio/*" else "video/*" })
            .putExtra(Intent.EXTRA_STREAM, item.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(send, "مشاركة"))
        } catch (_: Exception) {
            toast("تعذرت المشاركة")
        }
    }

    private fun showDetails(item: MediaEntry) {
        val details = buildString {
            append("الاسم: ${displayName(item)}\n")
            if (item.artist.isNotEmpty() && item.artist != "<unknown>") {
                append("الفنان: ${item.artist}\n")
            }
            append("المدة: ${fmt(item.durationMs)}\n")
            append("الحجم: ${formatSize(item.sizeBytes)}\n")
            append("النوع: ${item.mimeType}")
        }
        AlertDialog.Builder(this)
            .setTitle("تفاصيل الملف")
            .setMessage(details)
            .setPositiveButton("حسناً", null)
            .show()
    }

    private fun showSortDialog() {
        val options = arrayOf("حسب الاسم (أ-ي)", "الأحدث إضافة", "الأطول مدة", "الأكبر حجماً")
        AlertDialog.Builder(this)
            .setTitle("ترتيب القائمة")
            .setSingleChoiceItems(options, sortMode) { dlg, which ->
                sortMode = which
                prefs.edit().putInt("sort_mode", sortMode).apply()
                dlg.dismiss()
                applyFilterAndRender()
            }
            .show()
    }

    // ---------------- قوائم التشغيل ----------------

    private fun createPlaylist(name: String): String? {
        val n = name.trim()
        if (n.isEmpty()) return null
        if (!playlistMap.containsKey(n)) {
            playlistMap[n] = mutableListOf()
            savePlaylists()
        }
        return n
    }

    private fun addToPlaylistDialog(item: MediaEntry) {
        val names = playlistMap.keys.toList()
        val labels = (names + "➕ قائمة جديدة").toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("إضافة إلى قائمة تشغيل")
            .setItems(labels) { _, i ->
                if (i == names.size) {
                    askText("اسم القائمة الجديدة", "") { n ->
                        createPlaylist(n)?.let { addTo(it, item) }
                    }
                } else {
                    addTo(names[i], item)
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun addTo(name: String, item: MediaEntry) {
        val l = playlistMap.getOrPut(name) { mutableListOf() }
        val u = item.uri.toString()
        if (l.contains(u)) {
            toast("موجود بالفعل في القائمة")
        } else {
            l.add(u)
            savePlaylists()
            toast("انضاف إلى $name")
        }
    }

    private fun removeFromPlaylist(name: String, item: MediaEntry) {
        playlistMap[name]?.remove(item.uri.toString())
        savePlaylists()
        applyFilterAndRender()
    }

    private fun renamePlaylist(old: String) {
        askText("الاسم الجديد للقائمة", old) { n ->
            val t = n.trim()
            if (t.isEmpty()) return@askText
            if (playlistMap.containsKey(t) && t != old) {
                toast("توجد قائمة بهذا الاسم")
                return@askText
            }
            val out = LinkedHashMap<String, MutableList<String>>()
            playlistMap.forEach { (k, v) -> out[if (k == old) t else k] = v }
            playlistMap = out
            savePlaylists()
            applyFilterAndRender()
        }
    }

    private fun deletePlaylist(name: String) {
        AlertDialog.Builder(this)
            .setTitle("حذف القائمة؟")
            .setMessage(name)
            .setPositiveButton("حذف") { _, _ ->
                playlistMap.remove(name)
                savePlaylists()
                applyFilterAndRender()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun askText(title: String, initial: String, onOk: (String) -> Unit) {
        val et = EditText(this)
        et.setText(initial)
        et.setSelection(et.text.length)
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(et)
            .setPositiveButton("حفظ") { _, _ -> onOk(et.text.toString()) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    // ---------------- استعلامات MediaStore ----------------

    private fun queryAudio(): List<MediaEntry> {
        val out = mutableListOf<MediaEntry>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val selection = "${MediaStore.Audio.Media.IS_RINGTONE} = 0 AND " +
            "${MediaStore.Audio.Media.IS_NOTIFICATION} = 0 AND " +
            "${MediaStore.Audio.Media.IS_ALARM} = 0"
        val projection = arrayOf(
            BaseColumns._ID,
            MediaStore.MediaColumns.TITLE,
            MediaStore.Audio.AudioColumns.ARTIST,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.Audio.AudioColumns.ALBUM_ID,
            MediaStore.MediaColumns.MIME_TYPE
        )
        contentResolver.query(collection, projection, selection, null, null)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(BaseColumns._ID)
            val titleCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.TITLE)
            val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.ARTIST)
            val durCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DURATION)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.ALBUM_ID)
            val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val albumId = c.getLong(albumCol)
                val artUri = if (albumId > 0L) {
                    ContentUris.withAppendedId(
                        Uri.parse("content://media/external/audio/albumart"),
                        albumId
                    )
                } else null
                out.add(
                    MediaEntry(
                        id = id,
                        title = c.getString(titleCol) ?: "بدون عنوان",
                        artist = c.getString(artistCol) ?: "",
                        uri = ContentUris.withAppendedId(collection, id),
                        durationMs = c.getLong(durCol),
                        sizeBytes = c.getLong(sizeCol),
                        dateAddedSec = c.getLong(dateCol),
                        albumArtUri = artUri,
                        mimeType = c.getString(mimeCol) ?: "audio/mpeg",
                        isAudio = true
                    )
                )
            }
        }
        return out
    }

    private fun queryVideos(): List<MediaEntry> {
        val out = mutableListOf<MediaEntry>()
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            BaseColumns._ID,
            MediaStore.MediaColumns.TITLE,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE
        )
        contentResolver.query(collection, projection, null, null, null)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(BaseColumns._ID)
            val titleCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.TITLE)
            val durCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DURATION)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                out.add(
                    MediaEntry(
                        id = id,
                        title = c.getString(titleCol) ?: "بدون عنوان",
                        artist = "",
                        uri = ContentUris.withAppendedId(collection, id),
                        durationMs = c.getLong(durCol),
                        sizeBytes = c.getLong(sizeCol),
                        dateAddedSec = c.getLong(dateCol),
                        albumArtUri = null,
                        mimeType = c.getString(mimeCol) ?: "video/mp4",
                        isAudio = false
                    )
                )
            }
        }
        return out
    }

    private fun openVideoInApp(item: MediaEntry) {
        controller?.pause()
        startActivity(
            Intent(this, VideoPlayerActivity::class.java)
                .putExtra("uri", item.uri.toString())
                .putExtra("title", displayName(item))
        )
    }

    private fun openExternal(item: MediaEntry) {
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(item.uri, item.mimeType.ifBlank { "video/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(i)
        } catch (_: Exception) {
            toast("ما لقيت تطبيق خارجي يشغّل الملف")
        }
    }

    // ---------------- تحديث الواجهة والمؤقتات ----------------

    private fun updateBadges() {
        if (sleepDeadlineMs > System.currentTimeMillis()) {
            val remSec = (sleepDeadlineMs - System.currentTimeMillis()) / 1000L
            txtStatusBadges.text = "⏱ النوم خلال ${remSec / 60}:${"%02d".format(remSec % 60)}"
            txtStatusBadges.visibility = View.VISIBLE
        } else {
            txtStatusBadges.visibility = View.GONE
        }
    }

    private fun updateUi() {
        val c = controller ?: return
        val has = c.mediaItemCount > 0 && c.currentMediaItem != null
        val t = c.mediaMetadata.title
        txtSongTitle.text = if (has && !t.isNullOrEmpty()) t else "لا يوجد مقطع قيد التشغيل"
        seekBar.isEnabled = has
        btnPlayPause.text = if (c.isPlaying) "⏸" else "▶"
        btnPlayMode.text = when (currentPlayModeIndex(c)) {
            1 -> "🔁 نوع التشغيل: تكرار الكل"
            2 -> "🔂 نوع التشغيل: تكرار واحد"
            3 -> "🔀 نوع التشغيل: عشوائي"
            4 -> "🔀 نوع التشغيل: عشوائي + تكرار"
            else -> "▶ نوع التشغيل: متسلسل"
        }
        updateBadges()
        tick()
    }

    private fun tick() {
        if (sleepDeadlineMs > 0L && System.currentTimeMillis() >= sleepDeadlineMs) {
            sleepDeadlineMs = 0L
            controller?.pause()
            toast("توقف التشغيل حسب مؤقت النوم")
            updateBadges()
        } else if (sleepDeadlineMs > 0L) {
            updateBadges()
        }

        val c = controller
        if (c == null || c.mediaItemCount == 0 || c.currentMediaItem == null) {
            if (!dragging) {
                seekBar.progress = 0
                txtTime.text = "0:00 / 0:00"
            }
            return
        }
        val pos = c.currentPosition
        val dur = c.duration
        if (dur > 0 && !dragging) {
            seekBar.max = dur.toInt()
            seekBar.progress = pos.toInt().coerceIn(0, dur.toInt())
            txtTime.text = "${fmt(pos)} / ${fmt(dur)}"
        }
    }

    private fun fmt(ms: Long): String {
        if (ms < 0) return "0:00"
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) "%.1f MB".format(mb) else "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
