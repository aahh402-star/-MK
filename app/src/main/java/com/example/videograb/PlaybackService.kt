package com.example.videograb

import android.content.Context
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private var exoPlayer: ExoPlayer? = null

    private val stateListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            savePlaybackState(player)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .build()

        val prefs = getSharedPreferences("playback_state", Context.MODE_PRIVATE)
        player.shuffleModeEnabled = prefs.getBoolean("shuffle", false)
        player.repeatMode = prefs.getInt("repeat", Player.REPEAT_MODE_OFF)
        player.addListener(stateListener)

        val forwarding = object : ForwardingPlayer(player) {
            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands()
                    .buildUpon()
                    .add(Player.COMMAND_SEEK_BACK)
                    .add(Player.COMMAND_SEEK_FORWARD)
                    .build()
            }
        }

        exoPlayer = player
        session = MediaSession.Builder(this, forwarding).build()
    }

    private fun savePlaybackState(player: Player) {
        val prefs = getSharedPreferences("playback_state", Context.MODE_PRIVATE)
        val uri = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: ""
        prefs.edit()
            .putString("last_uri", uri)
            .putLong("last_pos", player.currentPosition.coerceAtLeast(0L))
            .putBoolean("shuffle", player.shuffleModeEnabled)
            .putInt("repeat", player.repeatMode)
            .apply()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = exoPlayer
        if (p != null) savePlaybackState(p)
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        exoPlayer?.let {
            savePlaybackState(it)
            it.removeListener(stateListener)
        }
        session?.release()
        exoPlayer?.release()
        session = null
        exoPlayer = null
        super.onDestroy()
    }
}
