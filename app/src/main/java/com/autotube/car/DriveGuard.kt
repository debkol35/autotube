package com.autotube.car

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service as AndroidService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Decides "moving" vs "parked" from the phone's GPS speed. The video picture is shown only in
 * [State.PARKED]; every other state (no permission, GPS off, no fix yet, signal lost, moving) hides
 * it and the sound keeps playing, like Android Auto itself does for video apps. It fails closed: if
 * the phone can't prove the car is parked, the picture stays hidden. "Parked" is only as good as
 * the last GPS reading, so it expires after [STALE_MS] without one (tunnel, underground car park).
 */
class DriveGuard(private val ctx: Context, private val onChange: (State) -> Unit) : LocationListener {

    enum class State { NO_PERMISSION, NO_GPS, WAITING, LOST, PARKED, MOVING }

    var state = State.WAITING
        private set

    private val lm = ctx.getSystemService(LocationManager::class.java)
    private var last: Location? = null
    private var fastFixes = 0
    private var slowSince = 0L
    private var lastReading = 0L
    private val main = Handler(Looper.getMainLooper())

    /** GPS readings are being asked for. */
    var running = false
        private set

    private val expire: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            if ((state == State.PARKED || state == State.MOVING) && SystemClock.elapsedRealtime() - lastReading >= STALE_MS) {
                last = null
                fastFixes = 0
                slowSince = 0
                set(State.LOST)
            }
            main.postDelayed(this, 1000)
        }
    }

    fun start() {
        stop()
        if (!hasLocation(ctx)) return set(State.NO_PERMISSION)
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            running = true
            main.postDelayed(expire, 1000)
            set(if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) State.WAITING else State.NO_GPS)
        } catch (e: SecurityException) {
            set(State.NO_PERMISSION)
        } catch (e: IllegalArgumentException) {
            set(State.NO_GPS) // phone without a GPS provider
        }
    }

    fun stop() {
        if (running) try { lm.removeUpdates(this) } catch (e: Exception) { Log.w(TAG, "removeUpdates", e) }
        running = false
        main.removeCallbacks(expire)
        last = null
        fastFixes = 0
        slowSince = 0
        state = State.WAITING // an old "parked" must not count when the lock is turned on again
    }

    override fun onLocationChanged(loc: Location) {
        val prev = last
        last = loc
        val speed: Float = when {
            loc.hasSpeed() -> loc.speed
            prev != null -> {
                val dt = (loc.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1e9f
                if (dt > 0.5f) prev.distanceTo(loc) / dt else return
            }
            else -> return
        }
        val now = SystemClock.elapsedRealtime()
        lastReading = now
        if (speed >= MOVING_MPS) {
            slowSince = 0
            // Two fast fixes in a row, so a single GPS jump while parked doesn't blank the video.
            // Before the first "parked" fix the picture is hidden anyway, so one is enough there.
            if (++fastFixes >= 2 || state != State.PARKED) set(State.MOVING)
        } else {
            fastFixes = 0
            if (speed < STOPPED_MPS) {
                if (slowSince == 0L) slowSince = now
                if (state != State.MOVING || now - slowSince >= STOP_HOLD_MS) set(State.PARKED)
            }
        }
    }

    // Abstract before API 30: must exist or Android 10 throws AbstractMethodError.
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onProviderEnabled(provider: String) {
        if (state == State.NO_GPS) set(State.WAITING)
    }

    override fun onProviderDisabled(provider: String) {
        last = null
        fastFixes = 0
        slowSince = 0
        set(State.NO_GPS)
    }

    private fun set(s: State) {
        if (s == state) return
        Log.d(TAG, "$state -> $s")
        state = s
        onChange(s)
    }

    companion object {
        private const val TAG = "DriveGuard"
        const val MOVING_MPS = 3.0f   // ~11 km/h
        const val STOPPED_MPS = 1.5f  // ~5 km/h
        const val STOP_HOLD_MS = 5000L
        const val STALE_MS = 10_000L  // readings normally come every second

        fun hasLocation(ctx: Context) =
            ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

        /** Needed in the car: there the app is not "on screen" as far as the phone is concerned. */
        fun hasBackgroundLocation(ctx: Context) =
            ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * Keeps the driving lock's GPS readings coming every second while the car screen is open. Android
 * gives apps it counts as in the background only a reading every 10 minutes or more, useless for
 * telling "parked" from "moving"; a location service in the foreground is exempt. Runs only while
 * the lock is on. If Android refuses it, the lock still fails closed ([DriveGuard.STALE_MS]).
 */
class LockService : AndroidService() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Driving lock", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "Shown while AutoTube is open in the car and the driving lock is on" })
            val n = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle("Driving lock is on")
                .setContentText("GPS checks that the car is parked while AutoTube is open in the car")
                .setOngoing(true)
                .build()
            startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            CarLog.add(this, "driving lock: GPS kept at full rate")
        } catch (e: Exception) {
            CarLog.add(this, "driving lock: GPS service refused: $e")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "driving-lock"
        private const val NOTIFICATION = 7302

        /** Plain startService: unlike startForegroundService it can't take the app down if refused. */
        fun start(ctx: Context) {
            try { ctx.startService(Intent(ctx, LockService::class.java)) }
            catch (e: Exception) { CarLog.add(ctx, "driving lock: GPS service not started: $e") }
        }

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, LockService::class.java)) } catch (e: Exception) { Log.w("LockService", "stop", e) }
        }
    }
}
