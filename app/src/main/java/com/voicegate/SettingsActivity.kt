package com.voicegate

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.app.NotificationManager
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class SettingsActivity : Activity() {

    private lateinit var dndSwitch: Switch
    private lateinit var dndWarn: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var batteryBtn: Button
    private lateinit var lockStatus: TextView
    private var pendingDnd = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
        }

        root.addView(TextView(this).apply {
            text = "Settings"
            setTextColor(Color.WHITE)
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })

        // ---- detection
        root.addView(sectionLabel("Speech detection"))
        val sensLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        val sens = SeekBar(this).apply {
            max = 100
            progress = Prefs.sensitivity(this@SettingsActivity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    sensLabel.text = sensName(p)
                    if (fromUser) Prefs.setSensitivity(this@SettingsActivity, p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        sensLabel.text = sensName(sens.progress)
        root.addView(sensLabel)
        root.addView(sens)
        root.addView(note(
            "Strict: ignores barks, TV, far voices. Sensitive: catches whispers, may record more noise. " +
                "Applies at next start."
        ))

        // ---- format
        root.addView(sectionLabel("Audio format"))
        val codecGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val codecWav = radio("WAV (lossless, crash-safe)")
        val codecAac = radio("AAC / M4A (small files, default)")
        codecGroup.addView(codecWav)
        codecGroup.addView(codecAac)
        if (Prefs.codec(this) == "aac") codecAac.isChecked = true else codecWav.isChecked = true
        codecGroup.setOnCheckedChangeListener { _, id ->
            Prefs.setCodec(this, if (id == codecAac.id) "aac" else "wav")
        }
        root.addView(codecGroup)

        root.addView(sectionLabel("AAC bitrate"))
        val bitrateLabel = TextView(this).apply {
            text = "${Prefs.bitrateKbps(this@SettingsActivity)} kbps"
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        val bitrate = SeekBar(this).apply {
            max = 128 - 32
            progress = Prefs.bitrateKbps(this@SettingsActivity) - 32
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    bitrateLabel.text = "${p + 32} kbps"
                    if (fromUser) Prefs.setBitrate(this@SettingsActivity, p + 32)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(bitrateLabel)
        root.addView(bitrate)
        root.addView(note("Speech is clear at 48 to 64 kbps. WAV ignores this."))

        // ---- DND
        root.addView(sectionLabel("During recording"))
        dndSwitch = Switch(this).apply {
            text = "Do Not Disturb (alarms only)"
            setTextColor(Color.WHITE)
            textSize = 15f
            isChecked = Prefs.dndWhileRecording(this@SettingsActivity)
            setPadding(0, dp(8), 0, dp(8))
            setOnCheckedChangeListener { btn, v ->
                if (!btn.isPressed) return@setOnCheckedChangeListener   // ignore programmatic changes
                if (v && !DndController.hasAccess(this@SettingsActivity)) {
                    pendingDnd = true
                    btn.isChecked = false
                    startActivity(DndController.requestAccessIntent())
                } else {
                    Prefs.setDndWhileRecording(this@SettingsActivity, v)
                }
                updateDndWarn()
            }
        }
        root.addView(dndSwitch)
        dndWarn = TextView(this).apply {
            text = "DND access not granted. Tap here to grant."
            setTextColor(0xFFEAB308.toInt())
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { startActivity(DndController.requestAccessIntent()) }
        }
        root.addView(dndWarn)
        root.addView(note(
            "Blocks calls and notifications while recording so nothing interrupts or leaks into the mic. " +
                "Previous mode is restored when recording stops."
        ))

        // ---- reliability
        root.addView(sectionLabel("Battery optimization"))
        batteryStatus = TextView(this).apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(batteryStatus)
        batteryBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFF1E293B.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { BatteryHelper.launchFix(this@SettingsActivity) }
        }
        root.addView(batteryBtn)
        root.addView(note(
            "Want: Unrestricted. Xiaomi, Oppo, Vivo, Samsung kill background services otherwise."
        ))

        // ---- lock screen indicator
        root.addView(sectionLabel("Lock screen indicator"))
        lockStatus = TextView(this).apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(lockStatus)
        root.addView(Button(this).apply {
            text = "Open notification settings"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFF1E293B.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, RecorderService.CHANNEL)
                    )
                }
            }
        })
        root.addView(note(
            "Shows Recording / Paused on lock screen. Phone setting must be: Lock screen notifications = " +
                "Show all content (not hide silent ones). Vivo/Xiaomi/Oppo: also allow Lock screen display for this app."
        ))

        // ---- reset
        root.addView(sectionLabel("Defaults"))
        root.addView(Button(this).apply {
            text = "Restore default settings"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFFEF4444.toInt())
                cornerRadius = dp(24).toFloat()
            }
            setOnClickListener { restoreDefaults() }
        })
        root.addView(note(
            "Detection 50, AAC/M4A, 64 kbps, Do Not Disturb on, battery Unrestricted."
        ))

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF0B1220.toInt(), 0xFF0F172A.toInt())
            )
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        if (pendingDnd && DndController.hasAccess(this)) {     // back from DND access screen
            pendingDnd = false
            Prefs.setDndWhileRecording(this, true)
            dndSwitch.isChecked = true
        }
        updateDndWarn()
        updateBattery()
        updateLock()
    }

    private fun updateLock() {
        RecorderService.ensureChannel(this)
        val nm = getSystemService(NotificationManager::class.java)
        val ch = nm.getNotificationChannel(RecorderService.CHANNEL)
        val ok = nm.areNotificationsEnabled() &&
            ch != null && ch.importance >= NotificationManager.IMPORTANCE_DEFAULT
        lockStatus.text = if (ok) "Current: Allowed" else "Current: Blocked (allow notifications)"
        lockStatus.setTextColor(if (ok) 0xFF22C55E.toInt() else 0xFFEF4444.toInt())
    }

    private fun updateDndWarn() {
        dndWarn.visibility =
            if (Prefs.dndWhileRecording(this) && !DndController.hasAccess(this)) View.VISIBLE else View.GONE
    }

    private fun updateBattery() {
        val s = BatteryHelper.state(this)
        batteryStatus.text = "Current: ${s.label}"
        batteryStatus.setTextColor(s.color)
        if (s == BatteryHelper.State.UNRESTRICTED) {
            batteryBtn.text = "Open battery settings"
        } else {
            batteryBtn.text = "Set to Unrestricted"
        }
    }

    private fun restoreDefaults() {
        Prefs.resetDefaults(this)
        Toast.makeText(this, "Defaults restored", Toast.LENGTH_SHORT).show()
        when {
            !DndController.hasAccess(this) -> {
                pendingDnd = true
                startActivity(DndController.requestAccessIntent())
            }
            BatteryHelper.state(this) != BatteryHelper.State.UNRESTRICTED ->
                BatteryHelper.launchFix(this)
        }
        recreate()
    }

    private fun sensName(p: Int): String = when {
        p < 25 -> "Strict ($p)"
        p < 45 -> "Careful ($p)"
        p <= 55 -> "Balanced ($p)"
        p < 75 -> "Sensitive ($p)"
        else -> "Very sensitive ($p)"
    }

    private fun sectionLabel(s: String) = TextView(this).apply {
        text = s
        setTextColor(0xFF38BDF8.toInt())
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(20), 0, dp(8))
    }

    private fun note(s: String) = TextView(this).apply {
        text = s
        setTextColor(0xFF94A3B8.toInt())
        textSize = 12f
        gravity = Gravity.START
        setPadding(0, dp(8), 0, 0)
    }

    private fun radio(label: String) = RadioButton(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 15f
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
