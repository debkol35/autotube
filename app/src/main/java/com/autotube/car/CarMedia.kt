package com.autotube.car

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import androidx.core.app.NotificationCompat
import com.google.android.apps.auto.sdk.notification.CarNotificationExtender
import java.net.HttpURLConnection
import java.net.URL

/**
 * AutoTube as a music app too. When the map (or another app) is put in front on the car screen,
 * the video page keeps playing in the background, and this media session lets Android Auto show an
 * AutoTube card in its side panel (title, picture, play/pause, ±10 s) and an "AutoTube Sound" page.
 * The steering-wheel buttons work through it as well. The player itself is the car screen's page.
 *
 * Android Auto ignores an app in the background asking to bring its own screen forward, so the
 * card and the Sound page cannot open the video themselves. When the Sound page is opened (a tap
 * on the card), AutoTube shows a car pop-up instead: "tap to show the video", which asks Android
 * Auto to open the video screen. The "AutoTube" (video) icon always works too.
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
    const val NOW_PLAYING_ID = "autotube:now-playing"
    const val SHOW_ID = "autotube:show-video"
    private const val POPUP_CHANNEL = "car_popup"
    private const val POPUP_ID = 41

    private val main = Handler(Looper.getMainLooper())
    private var session: MediaSession? = null
    private var app: Context? = null
    private var player: Player? = null

    private var playing = false
    private var positionMs = 0L
    private var durationMs = -1L
    private var title = ""
    private var source = "AutoTube"
    private var art: Bitmap? = null
    private var artKey: String? = null

    // Is the video screen in front, and since when is it hidden (see onSoundPageOpened).
    @Volatile private var videoInFront = false
    private var hiddenAt = 0L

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
        refreshList()
    }

    /** The car screen closed (car disconnected): nothing can play any more. */
    fun detach(p: Player) {
        if (player !== p) return
        player = null
        playing = false
        publish()
        session?.isActive = false
        refreshList()
    }

    /** Android Auto keeps the Sound page's list it fetched once: ask it to fetch again. */
    private fun refreshList() {
        main.post { MediaService.instance?.notifyChildrenChanged(MediaService.ROOT) }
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

    /**
     * What is playing: a title, who / where it is from, and a picture: [artUrl] (the page's own
     * artwork, e.g. a YouTube Music album cover) or else the YouTube thumbnail of [youTubeId].
     */
    fun setInfo(t: String, src: String, youTubeId: String?, artUrl: String? = null) {
        val key = artUrl ?: youTubeId?.let { "https://i.ytimg.com/vi/$it/mqdefault.jpg" }
        if (t == title && src == source && key == artKey) return
        title = t
        source = src
        if (key != artKey) {
            artKey = key
            art = null
            if (key != null) loadArt(key)
        }
        publishMetadata()
        refreshList()
    }

    /** The one item of Android Auto's "AutoTube Sound" page: what is playing (tap = play). */
    fun browseItems(): MutableList<MediaBrowser.MediaItem> {
        val open = player != null
        val d = MediaDescription.Builder()
            .setMediaId(if (open) SHOW_ID else NOW_PLAYING_ID)
            .setTitle(if (open) "Show the video" else "Start AutoTube first")
            .setSubtitle(
                if (open) "Now playing: " + title.ifEmpty { "AutoTube" }
                else "Tap the AutoTube icon (TV) in the app list to open the video",
            )
            .build()
        return mutableListOf(MediaBrowser.MediaItem(d, MediaBrowser.MediaItem.FLAG_PLAYABLE))
    }

    /** The car screen's activity came to the front (true) or went behind another app (false). */
    fun setVideoInFront(front: Boolean) {
        videoInFront = front
        if (front) cancelPopup() else hiddenAt = SystemClock.elapsedRealtime()
    }

    /**
     * Android Auto opened the "AutoTube Sound" page (a tap on the side card) while the video is
     * hidden: offer the video back with a car pop-up. Not right after hiding (that is the map
     * tap itself, when Android Auto refreshes the card) and only while the video screen exists.
     */
    fun onSoundPageOpened() {
        val since = SystemClock.elapsedRealtime() - hiddenAt
        if (player == null || videoInFront || since < 1500) return
        showPopup()
    }

    private fun showPopup() {
        val c = app ?: return
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        if (!nm.areNotificationsEnabled()) return log("car pop-up skipped: notifications are off for AutoTube")
        if (nm.getNotificationChannel(POPUP_CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(POPUP_CHANNEL, "Car screen pop-ups", NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = "On the car screen: tap to show AutoTube's video again" },
            )
        }
        // A car pop-up must never take the app down: Android Auto's builder throws on anything it
        // doesn't like (e.g. a heads-up without a picture).
        try {
            val car = CarNotificationExtender.Builder()
                .setTitle(title.ifEmpty { "AutoTube" })
                .setSubtitle("Tap to show the video")
                .setActionIntent(Intent().setComponent(ComponentName(c, CarService::class.java)))
                .setActionIconResId(R.drawable.ic_fit)
                .setShouldShowAsHeadsUp(true)
                .setThumbnail(art ?: appIcon(c)) // required for a heads-up pop-up
            val n = NotificationCompat.Builder(c, POPUP_CHANNEL)
                .setSmallIcon(R.drawable.ic_play)
                .setContentTitle("AutoTube")
                .setContentText("On the car screen: tap to show the video")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(60_000)
                .extend(car.build())
                .build()
            nm.notify(POPUP_ID, n)
            log("car pop-up shown: tap to show the video")
        } catch (e: Throwable) {
            log("car pop-up failed: $e")
        }
    }

    /** AutoTube's icon as a picture (the pop-up's fallback thumbnail). */
    private fun appIcon(c: Context): Bitmap {
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val d = c.packageManager.getApplicationIcon(c.packageName)
        d.setBounds(0, 0, size, size)
        d.draw(android.graphics.Canvas(bmp))
        return bmp
    }

    private fun cancelPopup() {
        app?.getSystemService(NotificationManager::class.java)?.cancel(POPUP_ID)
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
            // Android Auto shows this message on the card / Sound page.
            b.setState(PlaybackState.STATE_ERROR, 0, 0f)
                .setErrorMessage("Open AutoTube from the app list to start the video")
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
            // On the Sound page: shows the car pop-up, whose tap brings the video screen back.
            b.addCustomAction(PlaybackState.CustomAction.Builder(ACT_SHOW, "Show the video", R.drawable.ic_fit).build())
        }
        s.setPlaybackState(b.build())
    }

    private class Callback : MediaSession.Callback() {
        override fun onPlay() {
            val p = player
            if (p != null) return p.play()
            // e.g. Android Auto's "Start music automatically" when the car connects: nothing can
            // play before the video screen is open. Answer with a fresh error so it gives up.
            log("play asked, but the car screen isn't open")
            publishState()
        }
        override fun onPause() { player?.pause() }
        override fun onStop() { player?.pause() }
        override fun onSeekTo(pos: Long) { player?.seekTo(pos / 1000.0) }
        override fun onFastForward() { player?.skip(10.0) }
        override fun onRewind() { player?.skip(-10.0) }
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            if (mediaId == SHOW_ID && player != null) {
                // "Show the video" on the Sound page: Android Auto won't let AutoTube come forward
                // by itself, so offer the car pop-up, whose tap asks Android Auto to open it.
                log("Show the video tapped on the Sound page")
                showPopup()
                if (!playing) player?.play()
            } else onPlay()
        }
        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                ACT_BACK -> player?.skip(-10.0)
                ACT_FORWARD -> player?.skip(10.0)
                ACT_SHOW -> if (player != null) { log("Show the video button on the Sound page"); showPopup() }
            }
        }
    }

    // ------------------------------------------------------------------ picture

    private fun loadArt(url: String) {
        Thread {
            val bmp = try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.inputStream.use { BitmapFactory.decodeStream(it) }.also { c.disconnect() }
                    ?.let { scaleDown(it) }
            } catch (e: Exception) {
                Log.d(TAG, "picture: $e")
                null
            }
            if (bmp != null) main.post {
                if (artKey == url) {
                    art = bmp
                    publishMetadata()
                }
            }
        }.start()
    }

    /** Media pictures travel to Android Auto in every update: keep them small. */
    private fun scaleDown(b: Bitmap): Bitmap {
        val max = 480
        if (b.width <= max && b.height <= max) return b
        val f = max.toFloat() / maxOf(b.width, b.height)
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt().coerceAtLeast(1), (b.height * f).toInt().coerceAtLeast(1), true)
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        app?.let { CarLog.add(it, msg) }
    }
}

/**
 * Lets Android Auto find AutoTube's media session: its side-panel card and its "AutoTube Sound"
 * page (now playing, play/pause, ±10 s). The page lists one item, what is playing.
 */
class MediaService : MediaBrowserService() {
    override fun onCreate() {
        super.onCreate()
        sessionToken = CarMedia.session(this).sessionToken
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        val recent = rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true
        Log.i(TAG, "root asked by $clientPackageName, hints=${rootHints?.keySet()}")
        // "Resume what was playing" (e.g. at car start): impossible before the video screen is
        // open, so AutoTube offers nothing to resume and isn't started automatically.
        if (recent) return null
        return BrowserRoot(ROOT, null)
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        val caller = currentBrowserInfo.packageName
        Log.i(TAG, "list $parentId asked by $caller")
        result.sendResult(if (parentId == ROOT) CarMedia.browseItems() else mutableListOf())
    }

    companion object {
        const val ROOT = "root"
        private const val TAG = "MediaService"

        /** The running service (Android Auto is connected to it), for list refreshes. */
        @Volatile var instance: MediaService? = null
    }
}
