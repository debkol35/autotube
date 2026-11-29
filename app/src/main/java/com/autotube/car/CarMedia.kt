package com.autotube.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.media.MediaBrowserService
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/**
 * AutoTube as a music app too. When the map (or another app) is put in front on the car screen,
 * the video page keeps playing in the background, and this media session lets Android Auto show an
 * AutoTube card in its side panel: title, picture, play/pause, ±10 s and "Show the video". The
 * steering-wheel buttons work through it as well. The player itself is the car screen's web page.
 */
object CarMedia {
    interface Player {
        fun play()
        fun pause()
        fun skip(seconds: Double)
        fun seekTo(seconds: Double)
    }

    private const val TAG = "CarMedia"
    private const val ACT_BACK = "autotube.back10"
    private const val ACT_FORWARD = "autotube.forward10"
    private const val ACT_SHOW = "autotube.show"
    const val SHOW_ID = "autotube:show-video"

    private val main = Handler(Looper.getMainLooper())
    private var session: MediaSession? = null
    private var app: Context? = null
    private var player: Player? = null

    /** Set by the car screen's activity: brings the video back to the front of the car screen. */
    var showVideo: (() -> Unit)? = null

    private var playing = false
    private var positionMs = 0L
    private var durationMs = -1L
    private var title = ""
    private var source = "AutoTube"
    private var art: Bitmap? = null
    private var artId: String? = null

    // Audio focus is left to the WebView: Chromium already asks for it when the video plays and
    // pauses / lowers the video for calls, other music and navigation prompts. (A request of our
    // own would take the focus away from the WebView and pause the video.)

    /** The session (made on first use: by the car screen or when Android Auto asks for the service). */
    @Synchronized
    fun session(ctx: Context): MediaSession {
        session?.let { return it }
        val c = ctx.applicationContext
        app = c
        return MediaSession(c, "AutoTube").also {
            it.setCallback(Callback(), main)
            session = it
            publish()
        }
    }

    /** The car screen opened: it is now the player. */
    fun attach(ctx: Context, p: Player) {
        player = p
        session(ctx).isActive = true
        publish()
    }

    /** The car screen closed (car disconnected): nothing can play any more. */
    fun detach(p: Player) {
        if (player !== p) return
        player = null
        playing = false
        publish()
        session?.isActive = false
    }

    fun setPlaying(p: Boolean) {
        if (p == playing) return
        playing = p
        publish()
    }

    fun setPosition(seconds: Double, lengthSeconds: Double) {
        positionMs = (seconds * 1000).toLong().coerceAtLeast(0)
        val d = if (lengthSeconds > 0) (lengthSeconds * 1000).toLong() else -1L
        val newLength = d != durationMs
        durationMs = d
        if (newLength) publishMetadata()
        publishState()
    }

    /** What is playing: page title, site and (for YouTube) the video id for its picture. */
    fun setInfo(t: String, src: String, youTubeId: String?) {
        if (t == title && src == source && youTubeId == artId) return
        title = t
        source = src
        if (youTubeId != artId) {
            artId = youTubeId
            art = null
            if (youTubeId != null) loadThumbnail(youTubeId)
        }
        publishMetadata()
    }

    /** The one item Android Auto's AutoTube page lists: back to the video. */
    fun browseItems(): MutableList<MediaBrowser.MediaItem> {
        val d = MediaDescription.Builder()
            .setMediaId(SHOW_ID)
            .setTitle("Show the video")
            .setSubtitle(if (player != null && title.isNotEmpty()) title else "Opens AutoTube on the car screen")
            .build()
        return mutableListOf(MediaBrowser.MediaItem(d, MediaBrowser.MediaItem.FLAG_PLAYABLE))
    }

    // ------------------------------------------------------------------ session

    private fun publish() {
        publishMetadata()
        publishState()
    }

    private fun publishMetadata() {
        val s = session ?: return
        val m = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title.ifEmpty { "AutoTube" })
            .putString(MediaMetadata.METADATA_KEY_ARTIST, source)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title.ifEmpty { "AutoTube" })
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, source)
        if (durationMs > 0) m.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
        art?.let { m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it); m.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, it) }
        s.setMetadata(m.build())
    }

    private fun publishState() {
        val s = session ?: return
        val b = PlaybackState.Builder()
        if (player == null) {
            b.setState(PlaybackState.STATE_STOPPED, 0, 0f)
                .setErrorMessage("Open AutoTube on the car screen to play")
                .setActions(PlaybackState.ACTION_PLAY_FROM_MEDIA_ID)
        } else {
            b.setState(
                if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                positionMs, if (playing) 1f else 0f, SystemClock.elapsedRealtime(),
            )
            var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY_FROM_MEDIA_ID
            if (durationMs > 0) actions = actions or PlaybackState.ACTION_SEEK_TO
            b.setActions(actions)
            b.addCustomAction(PlaybackState.CustomAction.Builder(ACT_BACK, "Back 10 seconds", R.drawable.ic_rewind).build())
            b.addCustomAction(PlaybackState.CustomAction.Builder(ACT_FORWARD, "Forward 10 seconds", R.drawable.ic_forward).build())
            b.addCustomAction(PlaybackState.CustomAction.Builder(ACT_SHOW, "Show the video", R.drawable.ic_fit).build())
        }
        s.setPlaybackState(b.build())
    }

    private class Callback : MediaSession.Callback() {
        override fun onPlay() { player?.play() ?: log("play pressed, but the car screen isn't open") }
        override fun onPause() { player?.pause() }
        override fun onStop() { player?.pause() }
        override fun onSeekTo(pos: Long) { player?.seekTo(pos / 1000.0) }
        override fun onFastForward() { player?.skip(10.0) }
        override fun onRewind() { player?.skip(-10.0) }
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) { show("list item") }
        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                ACT_BACK -> player?.skip(-10.0)
                ACT_FORWARD -> player?.skip(10.0)
                ACT_SHOW -> show("button")
            }
        }

        private fun show(from: String) {
            val f = showVideo
            log("show the video ($from): " + if (f == null) "the car screen isn't open" else "asking Android Auto")
            f?.invoke()
        }
    }

    // ------------------------------------------------------------------ picture

    private fun loadThumbnail(id: String) {
        Thread {
            val bmp = try {
                val c = URL("https://i.ytimg.com/vi/$id/mqdefault.jpg").openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.inputStream.use { BitmapFactory.decodeStream(it) }.also { c.disconnect() }
            } catch (e: Exception) {
                Log.d(TAG, "thumbnail: $e")
                null
            }
            if (bmp != null) main.post {
                if (artId == id) {
                    art = bmp
                    publishMetadata()
                }
            }
        }.start()
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        app?.let { CarLog.add(it, msg) }
    }
}

/**
 * Lets Android Auto find AutoTube's media session (its side-panel card and media page). The page
 * lists a single item, "Show the video", which brings the car screen back to the front.
 */
class MediaService : MediaBrowserService() {
    override fun onCreate() {
        super.onCreate()
        sessionToken = CarMedia.session(this).sessionToken
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?) = BrowserRoot(ROOT, null)

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        result.sendResult(if (parentId == ROOT) CarMedia.browseItems() else mutableListOf())
    }

    private companion object { const val ROOT = "root" }
}
