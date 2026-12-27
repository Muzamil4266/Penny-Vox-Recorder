package com.voicegate

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.RecoverableSecurityException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private object Palette {
        val bg = 0xFF090D16.toInt()
        val card = 0xFF111827.toInt()
        val cardSubtle = 0xFF0E1525.toInt()
        val stroke = 0xFF1F2937.toInt()
        val textPrimary = 0xFFF8FAFC.toInt()
        val textSecondary = 0xFF94A3B8.toInt()
        val textMuted = 0xFF64748B.toInt()
        val green = 0xFF22C55E.toInt()
        val greenSoft = 0x2422C55E
        val orange = 0xFFF97316.toInt()
        val blue = 0xFF38BDF8.toInt()
        val blueSoft = 0x2438BDF8
        val yellow = 0xFFEAB308.toInt()
        val red = 0xFFEF4444.toInt()
        val redSoft = 0x1FEF4444
        val neutralSoft = 0xFF1E293B.toInt()
    }

    data class RecItem(
        val uri: Uri,
        val name: String,
        val sizeKb: Long,
        val dateMs: Long,
        val durMs: Long,
        val mime: String
    )

    private data class SegmentMark(val index: Int, val fileStartMs: Long, val durationMs: Long)

    private class RowViews(
        val btn: Button,
        val box: View,
        val seek: SeekBar,
        val time: TextView,
        val speedBtn: Button,
        val segScroll: HorizontalScrollView,
        val segRow: LinearLayout
    )

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var badgeDot: View
    private lateinit var badgeWrap: LinearLayout
    private lateinit var tvBadge: TextView
    private lateinit var tvTimer: TextView
    private lateinit var tvSegCount: TextView
    private lateinit var tvDb: TextView
    private lateinit var tvProb: TextView
    private lateinit var tvNotice: TextView
    private lateinit var meterDb: LevelMeterView
    private lateinit var meterProb: LevelMeterView
    private lateinit var btnRec: Button
    private lateinit var tvListHeader: TextView
    private lateinit var listBox: LinearLayout
    private lateinit var tvEmpty: TextView

    private var player: MediaPlayer? = null
    private var playingUri: Uri? = null
    private var active: RowViews? = null
    private var seeking = false
    private var playbackSpeed = 1f
    private var wasRunning = false
    private var badgeKey = ""
    private var loadGen = 0
    private var pendingDelete: RecItem? = null

    private val recPerm = 101
    private val reqDelete = 102

    private val projection = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.DISPLAY_NAME,
        MediaStore.Audio.Media.SIZE,
        MediaStore.Audio.Media.DATE_ADDED,
        MediaStore.Audio.Media.DURATION,
        MediaStore.Audio.Media.MIME_TYPE
    )

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            val fast = Status.running || (player != null && runCatching { player?.isPlaying == true }.getOrDefault(false))
            handler.postDelayed(this, if (fast) 40L else 500L)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Palette.bg
        window.navigationBarColor = Palette.bg
        buildUi()
        requestPerms()
        RecorderService.ensureChannel(this)
        restoreStuckDnd()
        firstRunSetup()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
        loadRecordings()
        if (Prefs.setupAsked(this) && !Prefs.dndAsked(this) &&
            Prefs.dndWhileRecording(this) && !DndController.hasAccess(this)
        ) {
            Prefs.setDndAsked(this, true)
            runCatching { startActivity(DndController.requestAccessIntent()) }
        }
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        stopPlayback()
        super.onDestroy()
    }

    private fun restoreStuckDnd() {
        val prev = Prefs.dndPrev(this)
        if (!Status.running && prev != -1) {
            DndController.restore(this, prev)
            Prefs.setDndPrev(this, -1)
        }
    }

    private fun firstRunSetup() {
        if (Prefs.setupAsked(this)) return
        AlertDialog.Builder(this)
            .setTitle("Setup")
            .setMessage(
                "1. Allow Unrestricted battery so recording is never killed.\n" +
                    "2. Allow Do Not Disturb access so calls and alerts do not interrupt recording."
            )
            .setCancelable(false)
            .setPositiveButton("Continue") { _, _ ->
                Prefs.setSetupAsked(this, true)
                if (BatteryHelper.state(this) != BatteryHelper.State.UNRESTRICTED)
                    BatteryHelper.launchFix(this)
            }
            .show()
    }

    // ------------------------------------------------------------------ UI build

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.bg)
        }

        // ---- Top bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(12))
        }
        val title = TextView(this).apply {
            text = "Penny Vox"
            setTextColor(Palette.textPrimary)
            textSize = 21f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        badgeDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { rightMargin = dp(6) }
            background = roundedBg(Palette.textMuted, 8)
        }
        tvBadge = TextView(this).apply {
            text = "IDLE"
            setTextColor(Palette.textSecondary)
            textSize = 10.5f
            letterSpacing = 0.06f
            setTypeface(typeface, Typeface.BOLD)
        }
        badgeWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedBg(Palette.card, 20, stroke = Palette.stroke)
            addView(badgeDot)
            addView(tvBadge)
        }

        val settingsBtn = pill("Settings", Palette.card, Palette.textPrimary, stroke = Palette.stroke).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }
        header.addView(title)
        header.addView(badgeWrap)
        header.addView(settingsBtn)
        root.addView(header)

        // ---- Hero Recorder Card
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = roundedBg(Palette.card, 20, stroke = Palette.stroke)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(20), dp(4), dp(20), dp(14)) }
        }

        // Clean stats header: duration + segments
        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, 0, 0, dp(16))
        }
        tvTimer = TextView(this).apply {
            text = "0:00"
            setTextColor(Palette.textPrimary)
            textSize = 34f
            fontFeatureSettings = "tnum"
            setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvSegCount = TextView(this).apply {
            text = "0 segments"
            setTextColor(Palette.textSecondary)
            textSize = 12.5f
            setPadding(0, 0, 0, dp(5))
        }
        statsRow.addView(tvTimer)
        statsRow.addView(tvSegCount)
        heroCard.addView(statsRow)

        val rowProb = meterRow("Human speech", true)
        meterProb = rowProb.second
        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(10))
        }
        val rowDb = meterRow("Microphone level", false)
        meterDb = rowDb.second
        heroCard.addView(rowProb.first)
        heroCard.addView(divider)
        heroCard.addView(rowDb.first)

        // Contextual notice (only visible on error or after an export)
        tvNotice = TextView(this).apply {
            setTextColor(Palette.textMuted)
            textSize = 11.5f
            visibility = View.GONE
            setPadding(0, dp(12), 0, 0)
        }
        heroCard.addView(tvNotice)
        root.addView(heroCard)

        // ---- Primary CTA
        btnRec = Button(this).apply {
            text = "Start Recording"
            textSize = 15.5f
            isAllCaps = false
            letterSpacing = 0.01f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(0xFF052E16.toInt())
            background = roundedBg(Palette.green, 28)
            stateListAnimator = null
            setOnClickListener { toggleRecording() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54)
            ).apply { setMargins(dp(20), 0, dp(20), dp(22)) }
        }
        root.addView(btnRec)

        // ---- Recordings header
        tvListHeader = TextView(this).apply {
            text = "Recordings"
            setTextColor(Palette.textSecondary)
            textSize = 12f
            letterSpacing = 0.06f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(22), 0, dp(20), dp(10))
        }
        root.addView(tvListHeader)

        // ---- Recordings list
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(28))
        }
        root.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(listBox)
        })

        tvEmpty = TextView(this).apply {
            text = "No recordings yet\nSpeech clips will appear here automatically."
            setTextColor(Palette.textMuted)
            textSize = 13.5f
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            background = roundedBg(Palette.cardSubtle, 16, stroke = Palette.stroke)
            setPadding(dp(24), dp(36), dp(24), dp(36))
        }
        listBox.addView(tvEmpty)

        setContentView(root)
    }

    private fun meterRow(label: String, isProb: Boolean): Pair<LinearLayout, LevelMeterView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val lbl = TextView(this).apply {
            text = label
            setTextColor(Palette.textSecondary)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valTv = TextView(this).apply {
            setTextColor(Palette.textPrimary)
            textSize = 12f
            fontFeatureSettings = "tnum"
            setTypeface(typeface, Typeface.BOLD)
        }
        top.addView(lbl)
        top.addView(valTv)
        val meter = LevelMeterView(this).apply {
            segmentCount = 36
            if (isProb) {
                gradient = intArrayOf(Palette.blue, Palette.green)
                markerFraction = Status.startThreshold
            } else {
                gradient = intArrayOf(Palette.green, Palette.yellow, Palette.red)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(10)
            ).apply { topMargin = dp(6) }
        }
        row.addView(top)
        row.addView(meter)
        if (isProb) tvProb = valTv else tvDb = valTv
        return row to meter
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
        setPadding(dp(12), dp(7), dp(12), dp(7))
    }

    private fun roundedBg(color: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            stroke?.let { setStroke(dp(1), it) }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun TextView.put(s: String) {
        if (text.toString() != s) text = s
    }

    // ------------------------------------------------------------------ permissions / record button

    private fun requestPerms() {
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.POST_NOTIFICATIONS)
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), recPerm)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == recPerm) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                toast("Microphone permission is required")
            loadRecordings()
        }
    }

    private fun toggleRecording() {
        if (Status.running) {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPerms(); return
        }
        if (!notificationsOk()) {
            AlertDialog.Builder(this)
                .setTitle("Notifications blocked")
                .setMessage("Lock screen status cannot show. Allow notifications for Penny Vox.")
                .setNegativeButton("Record anyway") { _, _ -> beginRecording() }
                .setPositiveButton("Open settings") { _, _ ->
                    runCatching { startActivity(notifSettingsIntent()) }
                }
                .show()
            return
        }
        beginRecording()
    }

    private fun beginRecording() {
        stopPlayback()
        startForegroundService(Intent(this, RecorderService::class.java))
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun notificationsOk(): Boolean {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        val ch = nm.getNotificationChannel(RecorderService.CHANNEL)
        return nm.areNotificationsEnabled() &&
            (ch == null || ch.importance >= android.app.NotificationManager.IMPORTANCE_DEFAULT)
    }

    private fun notifSettingsIntent(): Intent =
        Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, RecorderService.CHANNEL)

    // ------------------------------------------------------------------ per-tick refresh

    private fun refresh() {
        val running = Status.running
        if (running != wasRunning) {
            wasRunning = running
            if (running) {
                btnRec.background = roundedBg(Palette.red, 28)
                btnRec.setTextColor(Color.WHITE)
                stopPlayback()
            } else {
                btnRec.background = roundedBg(Palette.green, 28)
                btnRec.setTextColor(0xFF052E16.toInt())
                loadRecordings()
            }
        }

        btnRec.put(
            when {
                !running -> "Start Recording"
                Status.state == "SAVING" -> "Saving..."
                else -> "Stop Recording"
            }
        )
        btnRec.isEnabled = !(running && Status.state == "SAVING")

        val label = when {
            running && Status.micTaken -> "MIC BUSY"
            Status.state.startsWith("ERROR") -> "ERROR"
            else -> Status.state
        }
        if (label != badgeKey) {
            badgeKey = label
            val col = badgeColor(label)
            badgeDot.background = roundedBg(col, 8)
            tvBadge.text = label
            tvBadge.setTextColor(if (label == "IDLE") Palette.textSecondary else col)
        }

        val prob = if (running) Status.prob.coerceIn(0f, 1f) else 0f
        meterProb.markerFraction = Status.startThreshold
        meterProb.setLevel(prob)
        tvProb.put("${(prob * 100).toInt()}%")

        val db = if (running) Status.db.coerceIn(-80f, 0f) else -80f
        meterDb.setLevel((db + 80f) / 80f)
        tvDb.put(if (running) "${db.toInt()} dB" else "-- dB")

        tvTimer.put(fmtMs(Status.recordedMs))
        val segs = Status.segments
        tvSegCount.put(if (segs == 1) "1 segment" else "$segs segments")

        when {
            Status.state.startsWith("ERROR") -> {
                tvNotice.visibility = View.VISIBLE
                tvNotice.setTextColor(Palette.red)
                tvNotice.put(Status.state)
            }
            Status.lastExport.isNotEmpty() -> {
                tvNotice.visibility = View.VISIBLE
                tvNotice.setTextColor(Palette.textMuted)
                tvNotice.put("Last saved: ${Status.lastExport}")
            }
            else -> {
                tvNotice.visibility = View.GONE
            }
        }

        val mp = player
        val a = active
        if (mp != null && a != null && !seeking) {
            try {
                val pos = mp.currentPosition
                a.seek.progress = pos
                a.time.put("${fmtMs(pos.toLong())} / ${fmtMs(mp.duration.toLong())}")
            } catch (_: Exception) {}
        }
    }

    private fun badgeColor(s: String): Int = when (s) {
        "ERROR" -> Palette.red
        "MIC BUSY", "STARTING", "SAVING" -> Palette.yellow
        "RECORDING" -> Palette.orange
        "LISTENING" -> Palette.blue
        else -> Palette.textMuted
    }

    // ------------------------------------------------------------------ list

    private fun loadRecordings() {
        val gen = ++loadGen
        Thread {
            val items = queryItems()
            runOnUiThread { if (gen == loadGen && !isDestroyed) renderList(items) }
        }.start()
    }

    private fun cursorItem(c: Cursor, uri: Uri): RecItem = RecItem(
        uri = uri,
        name = c.getString(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)) ?: "recording",
        sizeKb = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)) / 1024,
        dateMs = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)) * 1000,
        durMs = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)),
        mime = c.getString(c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)) ?: "audio/mp4"
    )

    private fun queryItems(): List<RecItem> {
        val seen = HashSet<String>()
        val items = ArrayList<RecItem>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val activeBase = Status.activeBaseName

        for (s in Prefs.known(this)) {
            try {
                contentResolver.query(Uri.parse(s), projection, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        if (seen.add(s)) items.add(cursorItem(c, Uri.parse(s)))
                    } else {
                        Prefs.removeKnown(this, s)
                    }
                }
            } catch (_: Exception) {}
        }

        try {
            contentResolver.query(
                collection, projection,
                "${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?", arrayOf("pennyvox_%"),
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                while (c.moveToNext()) {
                    val uri = Uri.withAppendedPath(collection, c.getLong(idCol).toString())
                    if (seen.add(uri.toString())) {
                        items.add(cursorItem(c, uri))
                        Prefs.addKnown(this, uri.toString())
                    }
                }
            }
        } catch (_: Exception) {}

        // Private leftovers; skip .json/.jsonl sidecars and the currently active recording file
        File(getExternalFilesDir(null), "recordings")
            .listFiles { f ->
                f.isFile &&
                    f.extension !in setOf("json", "jsonl") &&
                    f.length() > 0 &&
                    f.nameWithoutExtension != activeBase
            }
            ?.forEach { f ->
                if (items.none { it.name == f.name }) {
                    items.add(
                        RecItem(
                            uri = Uri.fromFile(f),
                            name = f.name,
                            sizeKb = f.length() / 1024,
                            dateMs = f.lastModified(),
                            durMs = 0,
                            mime = when (f.extension) {
                                "m4a" -> "audio/mp4"
                                "aac" -> "audio/aac"
                                else -> "audio/wav"
                            }
                        )
                    )
                }
            }

        items.sortByDescending { it.dateMs }
        return items
    }

    private fun renderList(items: List<RecItem>) {
        if (playingUri != null && items.none { it.uri == playingUri }) stopPlayback()
        active = null
        listBox.removeAllViews()
        tvListHeader.text = if (items.isEmpty()) "RECORDINGS" else "RECORDINGS  •  ${items.size}"
        if (items.isEmpty()) {
            listBox.addView(tvEmpty)
            return
        }
        items.forEach { listBox.addView(buildRow(it)) }
    }

    private fun buildRow(item: RecItem): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBg(Palette.card, 16, stroke = Palette.stroke)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }

        val displayTitle = SimpleDateFormat("MMM d, yyyy  •  HH:mm", Locale.getDefault())
            .format(Date(item.dateMs))
        val name = TextView(this).apply {
            text = displayTitle
            setTextColor(Palette.textPrimary)
            textSize = 14.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        }
        val sub = TextView(this).apply {
            val ext = item.name.substringAfterLast('.', "").uppercase()
            text = buildString {
                if (item.durMs > 0) append(fmtMs(item.durMs)).append("  ·  ")
                append(fmtSize(item.sizeKb))
                if (ext.isNotEmpty()) append("  ·  ").append(ext)
            }
            setTextColor(Palette.textSecondary)
            textSize = 12f
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(name)
        textCol.addView(sub)

        val playBtn = pill("Play", Palette.greenSoft, Palette.green)
        val shareBtn = pill("Share", Palette.blueSoft, Palette.blue).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        }
        val delBtn = pill("Delete", Palette.redSoft, Palette.red).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        }

        topRow.addView(textCol)
        topRow.addView(playBtn)
        topRow.addView(shareBtn)
        topRow.addView(delBtn)

        val seek = SeekBar(this).apply {
            val greenTint = ColorStateList.valueOf(Palette.green)
            progressTintList = greenTint
            thumbTintList = greenTint
            progressBackgroundTintList = ColorStateList.valueOf(Palette.neutralSoft)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val time = TextView(this).apply {
            setTextColor(Palette.textSecondary)
            textSize = 11.5f
            fontFeatureSettings = "tnum"
            text = "0:00 / ${fmtMs(item.durMs)}"
            setPadding(dp(8), 0, dp(8), 0)
        }
        val speedBtn = pill(speedLabel(playbackSpeed), Palette.neutralSoft, Palette.textPrimary, stroke = Palette.stroke).apply {
            textSize = 11f
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(seek)
            addView(time)
            addView(speedBtn)
        }

        val segRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val segScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            addView(segRow)
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            addView(seekRow)
            addView(segScroll)
        }
        val rv = RowViews(playBtn, box, seek, time, speedBtn, segScroll, segRow)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                player?.seekTo(p)
                time.put("${fmtMs(p.toLong())} / ${fmtMs(player?.duration?.toLong() ?: 0L)}")
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) { seeking = false }
        })
        speedBtn.setOnClickListener { cycleSpeed(rv) }
        playBtn.setOnClickListener { togglePlay(item, rv) }
        shareBtn.setOnClickListener { shareItem(item) }
        delBtn.setOnClickListener { confirmDelete(item) }

        row.addView(topRow)
        row.addView(box)

        val mp = player
        if (mp != null && playingUri == item.uri) {
            active = rv
            box.visibility = View.VISIBLE
            seek.max = mp.duration.coerceAtLeast(1)
            playBtn.text = if (mp.isPlaying) "Pause" else "Play"
            loadSegmentsAsync(item, rv)
        }
        return row
    }

    // ------------------------------------------------------------------ share

    private fun shareItem(item: RecItem) {
        if (item.uri.scheme == "file") {
            toast("This clip is still in private storage and could not be exported yet")
            return
        }
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = item.mime
                putExtra(Intent.EXTRA_STREAM, item.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share recording"))
        } catch (e: Exception) {
            toast("Share failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ sidecar segments

    private fun loadSegmentsAsync(item: RecItem, rv: RowViews) {
        Thread {
            val marks = readSidecarSegments(item)
            if (marks.isEmpty()) return@Thread
            runOnUiThread {
                if (isDestroyed || active !== rv || playingUri != item.uri) return@runOnUiThread
                rv.segRow.removeAllViews()
                marks.forEach { m ->
                    val chip = pill(
                        "#${m.index} ${fmtMs(m.fileStartMs)}",
                        Palette.neutralSoft,
                        Palette.textSecondary,
                        stroke = Palette.stroke
                    ).apply {
                        textSize = 11f
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = dp(6) }
                        setOnClickListener {
                            player?.seekTo(m.fileStartMs.toInt())
                            rv.seek.progress = m.fileStartMs.toInt()
                            rv.time.put("${fmtMs(m.fileStartMs)} / ${fmtMs(player?.duration?.toLong() ?: 0L)}")
                        }
                    }
                    rv.segRow.addView(chip)
                }
                rv.segScroll.visibility = View.VISIBLE
            }
        }.start()
    }

    private fun readSidecarSegments(item: RecItem): List<SegmentMark> {
        val text = try {
            if (item.uri.scheme == "file") {
                val f = File(item.uri.path ?: return emptyList())
                val jsonFile = File(f.parentFile, f.nameWithoutExtension + ".json")
                if (jsonFile.exists()) jsonFile.readText() else return emptyList()
            } else {
                val jsonName = item.name.substringBeforeLast('.') + ".json"
                val sel = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                val args = arrayOf(jsonName, "Download/Penny Vox Recorder%")
                contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.MediaColumns._ID),
                    sel, args, null
                )?.use { c ->
                    if (!c.moveToFirst()) return emptyList()
                    val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                    val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                } ?: return emptyList()
            }
        } catch (_: Exception) {
            return emptyList()
        }

        return try {
            val arr = JSONObject(text).optJSONArray("segments") ?: return emptyList()
            val out = ArrayList<SegmentMark>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    SegmentMark(
                        index = o.optInt("index", i + 1),
                        fileStartMs = o.optLong("fileStartMs", 0L),
                        durationMs = o.optLong("durationMs", 0L)
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ------------------------------------------------------------------ playback

    private fun speedLabel(s: Float): String = when {
        s >= 1.9f -> "2\u00D7"
        s >= 1.4f -> "1.5\u00D7"
        else -> "1\u00D7"
    }

    private fun cycleSpeed(rv: RowViews) {
        playbackSpeed = when {
            playbackSpeed < 1.25f -> 1.5f
            playbackSpeed < 1.75f -> 2f
            else -> 1f
        }
        rv.speedBtn.text = speedLabel(playbackSpeed)
        val mp = player ?: return
        runCatching {
            val wasPlaying = mp.isPlaying
            mp.playbackParams = mp.playbackParams.setSpeed(playbackSpeed)
            if (!wasPlaying) mp.pause()
        }
    }

    private fun togglePlay(item: RecItem, rv: RowViews) {
        if (Status.running) {
            toast("Stop recording first, mic would hear playback")
            return
        }
        val cur = player
        if (cur != null && playingUri == item.uri) {
            try {
                if (cur.isPlaying) { cur.pause(); rv.btn.text = "Play" }
                else {
                    cur.start()
                    rv.btn.text = "Pause"
                    handler.removeCallbacks(ticker)
                    handler.post(ticker)
                }
            } catch (_: Exception) { stopPlayback() }
            return
        }

        stopPlayback()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            if (item.uri.scheme == "file") {
                val f = File(item.uri.path!!)
                if (!f.exists()) {
                    mp.release()
                    toast("File moved, refreshing list")
                    loadRecordings()
                    return
                }
                java.io.FileInputStream(f).use { mp.setDataSource(it.fd) }
            } else {
                mp.setDataSource(this, item.uri)
            }
            mp.prepare()
            if (playbackSpeed != 1f) {
                runCatching { mp.playbackParams = mp.playbackParams.setSpeed(playbackSpeed) }
            }
            mp.start()
        } catch (e: Exception) {
            runCatching { mp.release() }
            toast("Cannot play: ${e.message}")
            return
        }
        player = mp
        playingUri = item.uri
        active = rv
        rv.btn.text = "Pause"
        rv.speedBtn.text = speedLabel(playbackSpeed)
        rv.box.visibility = View.VISIBLE
        rv.seek.max = mp.duration.coerceAtLeast(1)
        rv.seek.progress = 0
        loadSegmentsAsync(item, rv)
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        mp.setOnCompletionListener { stopPlayback() }
        mp.setOnErrorListener { _, _, _ -> stopPlayback(); toast("Playback error"); true }
    }

    private fun stopPlayback() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playingUri = null
        active?.let {
            it.btn.text = "Play"
            it.box.visibility = View.GONE
            it.segScroll.visibility = View.GONE
            it.segRow.removeAllViews()
            it.seek.progress = 0
        }
        active = null
        seeking = false
    }

    // ------------------------------------------------------------------ delete

    private fun confirmDelete(item: RecItem) {
        AlertDialog.Builder(this)
            .setTitle("Delete recording?")
            .setMessage(item.name)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> doDelete(item) }
            .show()
    }

    private fun doDelete(item: RecItem) {
        if (playingUri == item.uri) stopPlayback()
        try {
            if (item.uri.scheme == "file") {
                val f = File(item.uri.path!!)
                f.delete()
                File(f.parentFile, f.nameWithoutExtension + ".json").delete()
                File(f.parentFile, f.nameWithoutExtension + ".jsonl").delete()
            } else {
                contentResolver.delete(item.uri, null, null)
                deleteSidecar(item.name)
            }
            Prefs.removeKnown(this, item.uri.toString())
            toast("Deleted")
            loadRecordings()
        } catch (e: RecoverableSecurityException) {
            pendingDelete = item
            startIntentSenderForResult(e.userAction.actionIntent.intentSender, reqDelete, null, 0, 0, 0)
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= 30) {
                pendingDelete = item
                val pi = MediaStore.createDeleteRequest(contentResolver, listOf(item.uri))
                startIntentSenderForResult(pi.intentSender, reqDelete, null, 0, 0, 0)
            } else {
                toast("Delete failed: ${e.message}")
            }
        } catch (e: Exception) {
            toast("Delete failed: ${e.message}")
        }
    }

    private fun deleteSidecar(mediaName: String) {
        runCatching {
            contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(mediaName.substringBeforeLast('.') + ".json", "Download/Penny Vox Recorder%")
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqDelete) {
            val item = pendingDelete
            pendingDelete = null
            if (resultCode == RESULT_OK && item != null) doDelete(item)
        }
    }

    // ------------------------------------------------------------------ misc

    private fun fmtMs(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    private fun fmtSize(kb: Long): String =
        if (kb >= 1024) String.format(Locale.US, "%.1f MB", kb / 1024.0) else "$kb KB"

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}