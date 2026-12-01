package com.voicegate

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings

object DndController {

    fun hasAccess(c: Context): Boolean {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.isNotificationPolicyAccessGranted
    }

    fun requestAccessIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Alarms-only. Returns previous filter, or null if not changed. */
    fun enable(c: Context): Int? {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) return null
        return try {
            val prev = nm.currentInterruptionFilter
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
            showVisuals(c, nm)
            prev
        } catch (_: Exception) {
            null
        }
    }

    /** DND often hides notification list + lock screen. Clear that so recorder status stays visible. Old mask saved. */
    private fun showVisuals(c: Context, nm: NotificationManager) {
        try {
            val p = nm.notificationPolicy
            if (p.suppressedVisualEffects != 0) {
                Prefs.setSuppressedPrev(c, p.suppressedVisualEffects)
                nm.notificationPolicy = NotificationManager.Policy(
                    p.priorityCategories, p.priorityCallSenders, p.priorityMessageSenders, 0
                )
            }
        } catch (_: Exception) {}
    }

    private fun restoreVisuals(c: Context, nm: NotificationManager) {
        val sup = Prefs.suppressedPrev(c)
        if (sup == -1) return
        try {
            val p = nm.notificationPolicy
            nm.notificationPolicy = NotificationManager.Policy(
                p.priorityCategories, p.priorityCallSenders, p.priorityMessageSenders, sup
            )
        } catch (_: Exception) {}
        Prefs.setSuppressedPrev(c, -1)
    }

    fun restore(c: Context, previous: Int?) {
        if (previous == null || previous < 0) return
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) return
        restoreVisuals(c, nm)
        val f = if (previous == NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
            NotificationManager.INTERRUPTION_FILTER_ALL else previous
        try {
            nm.setInterruptionFilter(f)
        } catch (_: Exception) {}
    }
}
