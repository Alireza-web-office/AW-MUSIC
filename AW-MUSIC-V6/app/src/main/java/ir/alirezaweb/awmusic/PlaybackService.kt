package ir.alirezaweb.awmusic

import android.app.*
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder

class PlaybackService : Service() {
    companion object { var onAction: ((String) -> Unit)? = null }
    private lateinit var session: MediaSession
    private var title = "AW MUSIC"
    private var artist = ""
    private var playing = false

    override fun onCreate() {
        super.onCreate()
        session = MediaSession(this, "AW MUSIC")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { onAction?.invoke("play") }
            override fun onPause() { onAction?.invoke("pause") }
            override fun onSkipToNext() { onAction?.invoke("next") }
            override fun onSkipToPrevious() { onAction?.invoke("previous") }
        })
        session.isActive = true
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("play", "پخش موسیقی", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra("title")?.let {
            title = it
            artist = intent.getStringExtra("artist").orEmpty()
            playing = intent.getBooleanExtra("playing", false)
        }
        show()
        intent?.action?.let { onAction?.invoke(it) }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun button(icon: Int, name: String): Notification.Action {
        val pending = PendingIntent.getService(this, name.hashCode(),
            Intent(this, PlaybackService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(icon, name, pending).build()
    }

    @Suppress("DEPRECATION")
    private fun show() {
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist).build())
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build())
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "play") else Notification.Builder(this)
        startForeground(1, builder.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title).setContentText(artist).setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(button(android.R.drawable.ic_media_previous, "previous"))
            .addAction(if (playing) button(android.R.drawable.ic_media_pause, "pause") else button(android.R.drawable.ic_media_play, "play"))
            .addAction(button(android.R.drawable.ic_media_next, "next"))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build())
    }

    override fun onTaskRemoved(rootIntent: Intent?) { stopSelf() }
    override fun onDestroy() { session.release(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
