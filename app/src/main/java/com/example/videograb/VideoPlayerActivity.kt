package com.example.videograb

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

class VideoPlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var btnSpeed: Button
    private lateinit var btnResize: Button
    private var resumePosition = 0L
    private var curSpeed = 1.0f
    private var zoomMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_player)

        playerView = findViewById(R.id.playerView)
        btnSpeed = findViewById(R.id.btnVideoSpeed)
        btnResize = findViewById(R.id.btnVideoResize)

        val title = intent.getStringExtra("title") ?: "فيديو"
        findViewById<TextView>(R.id.txtVideoTitle).text = title
        findViewById<Button>(R.id.btnVideoClose).setOnClickListener { finish() }

        btnSpeed.setOnClickListener {
            val speeds = arrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
            val labels = speeds.map { "${it}x" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("سرعة تشغيل الفيديو")
                .setItems(labels) { _, i ->
                    curSpeed = speeds[i]
                    player?.setPlaybackSpeed(curSpeed)
                    btnSpeed.text = "${curSpeed}x"
                }
                .show()
        }

        btnResize.setOnClickListener {
            zoomMode = !zoomMode
            playerView.resizeMode = if (zoomMode) {
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            } else {
                AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            btnResize.text = if (zoomMode) "ملء" else "ملاءمة"
        }

        val uriStr = intent.getStringExtra("uri") ?: ""
        val savedPos = if (uriStr.isNotEmpty()) {
            getSharedPreferences("video_pos", MODE_PRIVATE).getLong(uriStr, 0L)
        } else 0L
        resumePosition = savedInstanceState?.getLong("pos", savedPos) ?: savedPos
    }

    override fun onStart() {
        super.onStart()
        val uriStr = intent.getStringExtra("uri") ?: return
        val exo = ExoPlayer.Builder(this)
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .build()
        exo.setMediaItem(MediaItem.fromUri(Uri.parse(uriStr)))
        exo.setPlaybackSpeed(curSpeed)
        if (resumePosition > 0L) exo.seekTo(resumePosition)
        exo.prepare()
        exo.playWhenReady = true
        playerView.player = exo
        player = exo
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("pos", player?.currentPosition ?: resumePosition)
    }

    override fun onStop() {
        val pos = player?.currentPosition ?: resumePosition
        val dur = player?.duration ?: 0L
        resumePosition = pos
        val uriStr = intent.getStringExtra("uri") ?: ""
        if (uriStr.isNotEmpty()) {
            val sp = getSharedPreferences("video_pos", MODE_PRIVATE).edit()
            if (dur > 0L && pos >= dur - 3000L) sp.remove(uriStr) else sp.putLong(uriStr, pos)
            sp.apply()
        }
        playerView.player = null
        player?.release()
        player = null
        super.onStop()
    }
}
