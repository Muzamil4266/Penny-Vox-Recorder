package com.voicegate

import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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

    private object Palette {
        val bg = 0xFF090D16.toInt()
        val card = 0xFF111827.toInt()
        val stroke = 0xFF1F2937.toInt()
        val divider = 0xFF1E293B.toInt()
        val textPrimary = 0xFFF8FAFC.toInt()
        val textSecondary = 0xFF94A3B8.toInt()
        val green = 0xFF22C55E.toInt()
        val blue = 0xFF38BDF8.toInt()
        val yellow = 0xFFEAB308.toInt()
        val red = 0xFFEF4444.toInt()
        val redSoft = 0x1FEF4444
        val btnBg = 0xFF1E293B.toInt()
    }

    private lateinit var dndSwitch: Switch
    private lateinit var dndWarn: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var batteryBtn: Button
    private lateinit var lockStatus: TextView
    private var pendingDnd = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Palette.bg
        window.navigationBarColor = Palette.bg

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(36))
        }

        // ---- Top bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        header.addView(pill("Back", Palette.card, Palette.textPrimary, stroke = Palette.stroke).apply {
            setOnClickListener { finish() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(12) }
        })
        header.addView(TextView(this).apply {
            text = "Settings"
            setTextColor(Palette.textPrimary)
            textSize = 21f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        root.addView(header)

        // ---- Card 1: Speech detection
        root.addView(sectionLabel("SPEECH DETECTION"))
        val detectCard = card()
        val sensTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sensTitle = TextView(this).apply {
            text = "Sensitivity"
            setTextColor(Palette.textPrimary)
            textSize = 14.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sensLabel = TextView(this).apply {
            setTextColor(Palette.blue)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }
        sensTop.addView(sensTitle)
        sensTop.addView(sensLabel)
        val sens = SeekBar(this).apply {
            max = 100
            progress = Prefs.sensitivity(this@SettingsActivity)
            progressTintList = ColorStateList.valueOf(Palette.blue)
            thumbTintList = ColorStateList.valueOf(Palette.blue)
            progressBackgroundTintList = ColorStateList.valueOf(Palette.btnBg)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    sensLabel.text = sensName(p)
                    if (fromUser) {
                        Prefs.setSensitivity(this@SettingsActivity, p)
                        Status.liveSensitivity = p
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        sensLabel.text = sensName(sens.progress)
        detectCard.addView(sensTop)
        detectCard.addView(sens)
        detectCard.addView(note("Strict ignores noise and TV; Sensitive catches whispers. Applies live while recording."))
        root.addView(detectCard)

        // ---- Card 2: Audio format & bitrate
        root.addView(sectionLabel("AUDIO FORMAT"))
        val formatCard = card()
        val codecGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val codecAac = radio("AAC / M4A  (small, crash-safe)")
        val codecWav = radio("WAV  (lossless, larger files)")
        codecGroup.addView(codecAac)
        codecGroup.addView(codecWav)
        if (Prefs.codec(this) == "aac") codecAac.isChecked = true else codecWav.isChecked = true
        codecGroup.setOnCheckedChangeListener { _, id ->
            Prefs.setCodec(this, if (id == codecAac.id) "aac" else "wav")
        }
        formatCard.addView(codecGroup)
        formatCard.addView(divider())

        val brTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        val brTitle = TextView(this).apply {
            text = "AAC bitrate"
            setTextColor(Palette.textPrimary)
            textSize = 14.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val bitrateLabel = TextView(this).apply {
            text = "${Prefs.bitrateKbps(this@SettingsActivity)} kbps"
            setTextColor(Palette.green)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }
        brTop.addView(brTitle)
        brTop.addView(bitrateLabel)
        val bitrate = SeekBar(this).apply {
            max = 128 - 32
            progress = Prefs.bitrateKbps(this@SettingsActivity) - 32
            progressTintList = ColorStateList.valueOf(Palette.green)
            thumbTintList = ColorStateList.valueOf(Palette.green)
            progressBackgroundTintList = ColorStateList.valueOf(Palette.btnBg)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    bitrateLabel.text = "${p + 32} kbps"
                    if (fromUser) Prefs.setBitrate(this@SettingsActivity, p + 32)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        formatCard.addView(brTop)
        formatCard.addView(bitrate)
        formatCard.addView(note("48–64 kbps is crisp for speech. Ignored when using WAV."))
        root.addView(formatCard)

        // ---- Card 3: Recording behavior
        root.addView(sectionLabel("DURING RECORDING"))
        val behaviorCard = card()
        dndSwitch = Switch(this).apply {
            text = "Do Not Disturb (alarms only)"
            setTextColor(Palette.textPrimary)
            textSize = 14.5f
            isChecked = Prefs.dndWhileRecording(this@SettingsActivity)
            thumbTintList = ColorStateList.valueOf(Palette.textPrimary)
            trackTintList = ColorStateList.valueOf(Palette.btnBg)
            setPadding(0, dp(2), 0, dp(2))
            setOnCheckedChangeListener { btn, v ->
                if (!btn.isPressed) return@setOnCheckedChangeListener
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
        behaviorCard.addView(dndSwitch)
        dndWarn = TextView(this).apply {
            text = "DND access required — tap here to grant."
            setTextColor(Palette.yellow)
            textSize = 12f
            setPadding(0, dp(6), 0, dp(2))
            setOnClickListener { startActivity(DndController.requestAccessIntent()) }
        }
        behaviorCard.addView(dndWarn)
        behaviorCard.addView(note("Silences calls and alerts while recording and restores your previous mode afterward."))
        root.addView(behaviorCard)

        // ---- Card 4: Reliability / System health
        root.addView(sectionLabel("RELIABILITY"))
        val sysCard = card()

        val batRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val batTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(10)
            }
        }
        batTextCol.addView(TextView(this).apply {
            text = "Battery usage"
            setTextColor(Palette.textPrimary)
            textSize = 14.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        batteryStatus = TextView(this).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), 0, 0)
        }
        batTextCol.addView(batteryStatus)
        batteryBtn = pill("Open", Palette.btnBg, Palette.textPrimary, stroke = Palette.stroke).apply {
            setOnClickListener { BatteryHelper.launchFix(this@SettingsActivity) }
        }
        batRow.addView(batTextCol)
        batRow.addView(batteryBtn)
        sysCard.addView(batRow)
        sysCard.addView(note("Keep Unrestricted so the phone does not kill background recording."))

        sysCard.addView(divider())

        val lockRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val lockTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(10)
            }
        }
        lockTextCol.addView(TextView(this).apply {
            text = "Lock screen status"
            setTextColor(Palette.textPrimary)
            textSize = 14.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        lockStatus = TextView(this).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), 0, 0)
        }
        lockTextCol.addView(lockStatus)
        val lockBtn = pill("Open", Palette.btnBg, Palette.textPrimary, stroke = Palette.stroke).apply {
            setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, RecorderService.CHANNEL)
                    )
                }
            }
        }
        lockRow.addView(lockTextCol)
        lockRow.addView(lockBtn)
        sysCard.addView(lockRow)
        sysCard.addView(note("Shows live Recording / Paused indicator on the lock screen."))
        root.addView(sysCard)

        // ---- Reset
        root.addView(Button(this).apply {
            text = "Restore default settings"
            textSize = 14f
            isAllCaps = false
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(Palette.red)
            background = roundedBg(Palette.redSoft, 24, stroke = 0x33EF4444)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(24) }
            setOnClickListener { restoreDefaults() }
        })
        root.addView(TextView(this).apply {
            text = "Defaults: Sensitivity 50 · AAC/M4A · 64 kbps · DND on · Unrestricted battery"
            setTextColor(Palette.textSecondary)
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setBackgroundColor(Palette.bg)
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        if (pendingDnd && DndController.hasAccess(this)) {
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
        lockStatus.text = if (ok) "Allowed" else "Blocked"
        lockStatus.setTextColor(if (ok) Palette.green else Palette.red)
    }

    private fun updateDndWarn() {
        dndWarn.visibility =
            if (Prefs.dndWhileRecording(this) && !DndController.hasAccess(this)) View.VISIBLE else View.GONE
    }

    private fun updateBattery() {
        val s = BatteryHelper.state(this)
        batteryStatus.text = s.label
        batteryStatus.setTextColor(s.color)
        batteryBtn.text = if (s == BatteryHelper.State.UNRESTRICTED) "Settings" else "Fix"
    }

    private fun restoreDefaults() {
        Prefs.resetDefaults(this)
        Status.liveSensitivity = Prefs.DEF_SENS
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

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = roundedBg(Palette.card, 18, stroke = Palette.stroke)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(Palette.divider)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            setMargins(0, dp(14), 0, dp(14))
        }
    }

    private fun sectionLabel(s: String) = TextView(this).apply {
        text = s
        setTextColor(Palette.textSecondary)
        textSize = 11f
        letterSpacing = 0.08f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(4), dp(18), 0, dp(8))
    }

    private fun note(s: String) = TextView(this).apply {
        text = s
        setTextColor(Palette.textSecondary)
        textSize = 11.5f
        gravity = Gravity.START
        setPadding(0, dp(8), 0, 0)
    }

    private fun radio(label: String) = RadioButton(this).apply {
        text = label
        setTextColor(Palette.textPrimary)
        textSize = 14f
        buttonTintList = ColorStateList.valueOf(Palette.green)
        setPadding(dp(4), dp(6), 0, dp(6))
    }

    private fun pill(
        label: String,
        bgColor: Int,
        textColor: Int = Color.WHITE,
        stroke: Int? = null
    ): Button = Button(this).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(textColor)
        background = roundedBg(bgColor, 18, stroke)
        stateListAnimator = null
        minWidth = 0; minimumWidth = 0
        minHeight = 0; minimumHeight = 0
        setPadding(dp(14), dp(7), dp(14), dp(7))
    }

    private fun roundedBg(color: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            stroke?.let { setStroke(dp(1), it) }
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}