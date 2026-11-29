package com.autotube.car

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

/** The car screen on the phone itself, to try things out without the car. */
class PreviewActivity : Activity() {
    private lateinit var screen: CarScreen

    // Test builds: the "as_car" extra runs the preview like the car screen (plays on in the
    // background, media session), so background play can be checked on an emulator.
    private val asCar by lazy {
        intent.getBooleanExtra("as_car", false) && applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screen = CarScreen(this, inCar = false, carLike = asCar)
        setContentView(screen)
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        screen.start()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!screen.handleBack()) super.onBackPressed()
    }

    override fun onPause() {
        super.onPause()
        if (!asCar) screen.pause()
    }

    override fun onResume() {
        super.onResume()
        if (!asCar) screen.resume()
    }

    override fun onDestroy() {
        screen.destroy()
        super.onDestroy()
    }
}
