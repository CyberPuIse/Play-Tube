package com.play.tube.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.play.tube.R
import com.play.tube.ui.MainActivity
import com.play.tube.ui.music.NowPlayingActivity

/**
 * Background playback with native previous / play-pause / next controls.
 * The session uses the app-queue-aware player, including for videos whose
 * raw ExoPlayer timeline contains only the current item. Next changes tracks;
 * it is not a ten-second seek. Favorites remain available inside the app.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private val playbackListener = object : PlaybackCenter.Listener {
        override fun onItemChanged(entry: QueueEntry?) {
            updateSessionActivity()
            updateCustomLayout()
        }

        override fun onFavoriteChanged(url: String, isFavorite: Boolean) {
            updateCustomLayout()
        }
    }

    override fun onCreate() {
        super.onCreate()
        PlaybackCenter.init(this)
        // PlayTube-branded notification: red play-button status icon + own channel name.
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelName(R.string.notif_channel_playback)
                .build()
                .also { it.setSmallIcon(R.drawable.ic_notification) }
        )
        mediaSession = MediaSession.Builder(this, PlaybackCenter.sessionPlayer)
            .setCallback(SessionCallback())
            .setSessionActivity(sessionActivity())
            // Android 13+ keeps the transport slots instead of filling a
            // missing Next slot with a custom favorite/heart action.
            .setSessionExtras(Bundle().apply {
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
            })
            .build()
        updateCustomLayout()
        PlaybackCenter.addListener(playbackListener)
    }

    /**
     * Extra notification buttons next to previous / play-pause / next:
     * a heart that reflects the favorite state, and Close (stops playback
     * and removes the notification).
     */
    private fun updateCustomLayout() {
        val favorite = PlaybackCenter.isCurrentFavorite()
        val favoriteButton = CommandButton.Builder()
            .setDisplayName(getString(if (favorite) R.string.notif_unfavorite else R.string.notif_favorite))
            .setIconResId(if (favorite) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
            .setSessionCommand(SessionCommand(ACTION_FAV, Bundle.EMPTY))
            .build()
        val closeButton = CommandButton.Builder()
            .setDisplayName(getString(R.string.notif_close))
            .setIconResId(R.drawable.ic_close)
            .setSessionCommand(SessionCommand(ACTION_CLOSE, Bundle.EMPTY))
            .build()
        mediaSession?.setCustomLayout(listOf(favoriteButton, closeButton))
    }

    /** Opens the music view for audio, or the main app for video playback. */
    private fun sessionActivity(): PendingIntent {
        val target = if (PlaybackCenter.mode == PlaybackCenter.Mode.AUDIO) {
            NowPlayingActivity::class.java
        } else {
            MainActivity::class.java
        }
        val intent = Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun updateSessionActivity() {
        mediaSession?.setSessionActivity(sessionActivity())
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    /**
     * App swiped away from the recent apps list: a video must not keep
     * playing (and streaming data) invisibly, so everything stops. Music is
     * meant to continue in the background, so it keeps playing.
     */
    /**
     * Swiping PlayTube away from Recent apps ends playback for good (like a normal app).
     * If no download is running either, the whole process is closed so nothing stays in the
     * background; a running download keeps its own DownloadService alive.
     */
    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        PlaybackCenter.stopPlayback()
        stopSelf()
        val app = applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (!com.play.tube.download.DownloadCenter.anyRunning(app)) {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }, 600)
    }

    override fun onDestroy() {
        PlaybackCenter.removeListener(playbackListener)
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    private inner class SessionCallback : MediaSession.Callback {
        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent
        ): Boolean {
            if (intent.action != Intent.ACTION_MEDIA_BUTTON) return false
            val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                ?: return false
            // Media3 1.3.1 otherwise waits for a possible double-tap, and a
            // second quick notification tap can become Next. Only bypass that
            // gesture recognizer for the notification controller, not headsets.
            return NotificationTransport.handle(
                session.player,
                session.isMediaNotificationController(controllerInfo),
                event.action,
                event.keyCode,
                event.repeatCount
            )
        }

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            // Retain the existing custom command API for external controllers;
            // the visible notification adds only a favorite heart and a close button.
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(ACTION_FAV, Bundle.EMPTY))
                .add(SessionCommand(ACTION_PREV, Bundle.EMPTY))
                .add(SessionCommand(ACTION_NEXT, Bundle.EMPTY))
                .add(SessionCommand(ACTION_CLOSE, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            return when (customCommand.customAction) {
                ACTION_FAV -> {
                    PlaybackCenter.toggleFavoriteCurrent()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_PREV -> {
                    PlaybackCenter.previous()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_NEXT -> {
                    PlaybackCenter.next()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_CLOSE -> {
                    PlaybackCenter.stopPlayback()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                else -> Futures.immediateFuture(
                    SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED)
                )
            }
        }
    }

    companion object {
        const val ACTION_FAV = "com.play.tube.action.FAVORITE"
        const val ACTION_PREV = "com.play.tube.action.PREVIOUS"
        const val ACTION_NEXT = "com.play.tube.action.NEXT"
        const val ACTION_CLOSE = "com.play.tube.action.CLOSE"
    }
}
