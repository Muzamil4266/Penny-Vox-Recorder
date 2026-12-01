package com.voicegate

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

object BatteryHelper {

    enum class State(val label: String, val color: Int) {
        UNRESTRICTED("Unrestricted", 0xFF22C55E.toInt()),
        OPTIMIZED("Optimized (may be killed)", 0xFFEAB308.toInt()),
        RESTRICTED("Restricted (will be killed)", 0xFFEF4444.toInt())
    }

    fun state(c: Context): State {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
        return when {
            am.isBackgroundRestricted -> State.RESTRICTED
            pm.isIgnoringBatteryOptimizations(c.packageName) -> State.UNRESTRICTED
            else -> State.OPTIMIZED
        }
    }

    /** Optimized -> direct allow dialog. Restricted -> app info page (user must lift it there). */
    fun fixIntent(c: Context): Intent = when (state(c)) {
        State.OPTIMIZED -> Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}")
        )
        State.RESTRICTED -> Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}")
        )
        State.UNRESTRICTED -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    }

    fun launchFix(c: Context) {
        try {
            c.startActivity(fixIntent(c))
        } catch (_: Exception) {
            runCatching { c.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }
}
