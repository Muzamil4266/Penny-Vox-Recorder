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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    data class RecItem(
        val uri: Uri,
        val name: String,
        val sizeKb: Long,
        val dateMs: Long,
        val durMs: Long,
        val mime: String
    )

    private class RowViews(val btn: Button, val box: View, val seek: SeekBar, val time: TextView)

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var tvBadge: TextView
    private lateinit var tvDb: TextView
    private lateinit var tvProb: TextView
    private lateinit var tvInfo: TextView
    private lateinit var meterDb: LevelMeterView
    private lateinit var meterProb: LevelMeterView
    private lateinit var btnRec: Button
    private lateinit var listBox: LinearLayout
    private lateinit var tvEmpty: TextView

    private var player: MediaPlayer? = null
    private var playingUri: Uri? = null
    private var active: RowViews? = null
    private var seeking = false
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
            handler.postDelayed(this, 40)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        requestPerms()
        RecorderService.ensureChannel(this)
        restoreStuckDnd()
        firstRunSetup()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)          // only ticks while visible: no background battery drain
        loadRecordings()
        // step 2 of first-run setup: DND access, after battery step is done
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

    /** If process was killed mid-recording, DND would stay on forever. Undo it. */
    private fun restoreStuckDnd() {
        val prev = Prefs.dndPrev(this)
        if (!Status.running && prev != -1) {
            DndController.restore(this, prev)
            Prefs.setDndPrev(this, -1)
        }
    }

    /** Defaults are DND on + battery Unrestricted. Both need user approval once. */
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
        val bg = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF0B1220.toInt(), 0xFF0F172A.toInt(), 0xFF111827.toInt())
        )
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(20), dp(20), dp(10))
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Penny Vox"
            setTextColor(Color.WHITE)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvBadge = TextView(this).apply {
            text = "IDLE"
            setTextColor(0xFF0B1220.toInt())
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedBg(0xFF94A3B8.toInt(), 20)
        }
        val settingsBtn = pill("Settings", 0xFF1E293B.toInt(), stroke = 0x33FFFFFF).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }
        header.addView(title)
        header.addView(tvBadge)
        header.addView(settingsBtn)
        root.addView(header)

        val metersCard = card()
        val rowProb = meterRow("Human speech", true)
        meterProb = rowProb.second
        val rowDb = meterRow("Microphone level", false)
        meterDb = rowDb.second
        metersCard.addView(rowProb.first)
        metersCard.addView(rowDb.first)
        root.addView(metersCard)

        tvInfo = TextView(this).apply {
            setTextColor(0xFF94A3B8.toInt())
            textSize = 12f
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        root.addView(tvInfo)

        btnRec = Button(this).apply {
            text = "Start Recording"
            textSize = 16f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg(0xFF22C55E.toInt(), 30)
            stateListAnimator = null
            setOnClickListener { toggleRecording() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { setMargins(dp(20), dp(8), dp(20), dp(16)) }
        }
        root.addView(btnRec)

        root.addView(TextView(this).apply {
            text = "Recordings"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(20), dp(4), dp(20), dp(8))
        })

        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(24))
        }
        root.addView(ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(listBox)
        })

        tvEmpty = TextView(this).apply {
            text = "No recordings yet.\nTap Start Recording. Speech is saved here automatically."
            setTextColor(0xFF64748B.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(40), dp(20), dp(40))
        }
        listBox.addView(tvEmpty)

        setContentView(root)
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = roundedBg(0x1AFFFFFF, 20, stroke = 0x22FFFFFF)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(dp(20), dp(8), dp(20), dp(4)) }
    }

    private fun meterRow(label: String, isProb: Boolean): Pair<LinearLayout, LevelMeterView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val lbl = TextView(this).apply {
            text = label
            setTextColor(0xFFCBD5E1.toInt())
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
        }
        top.addView(lbl)
        top.addView(valTv)
        val meter = LevelMeterView(this).apply {
            segmentCount = 32
            if (isProb) {
                gradient = intArrayOf(0xFF38BDF8.toInt(), 0xFF22C55E.toInt())
                markerFraction = Status.startThreshold
            } else {
                gradient = intArrayOf(0xFF22C55E.toInt(), 0xFFEAB308.toInt(), 0xFFEF4444.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(14)
            ).apply { topMargin = dp(6) }
        }
        row.addView(top)
        row.addView(meter)
        if (isProb) tvProb = valTv else tvDb = valTv
        return row to meter
    }

    private fun pill(label: String, color: Int, stroke: Int? = null): Button = Button(this).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = roundedBg(color, 20, stroke)
        stateListAnimator = null
        minWidth = 0; minimumWidth = 0
        minHeight = 0; minimumHeight = 0
        setPadding(dp(14), dp(8), dp(14), dp(8))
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
                need.add(Manifest.permission.READ_MEDIA_AUDIO)     // lets list find recordings in any folder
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
        stopPlayback()   // speaker output would be heard by the VAD
        startForegroundService(Intent(this, RecorderService::class.java))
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
            btnRec.background = roundedBg(if (running) 0xFFEF4444.toInt() else 0xFF22C55E.toInt(), 30)
            if (running) stopPlayback() else loadRecordings()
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
            tvBadge.text = label
            tvBadge.background = roundedBg(badgeColor(label), 20)
        }

        val prob = if (running) Status.prob.coerceIn(0f, 1f) else 0f
        meterProb.markerFraction = Status.startThreshold
        meterProb.setLevel(prob)
        tvProb.put("${(prob * 100).toInt()}%")

        val db = if (running) Status.db.coerceIn(-80f, 0f) else -80f
        meterDb.setLevel((db + 80f) / 80f)
        tvDb.put(if (running) "${db.toInt()} dB" else "-- dB")

        var info = "Segments: ${Status.segments}   •   Duration: ${fmtMs(Status.recordedMs)}"
        if (Status.state.startsWith("ERROR")) info += "\n${Status.state}"
        else if (Status.lastExport.isNotEmpty()) info += "\nSaved: ${Status.lastExport}"
        tvInfo.put(info)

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
        "ERROR" -> 0xFFEF4444.toInt()
        "MIC BUSY", "STARTING", "SAVING" -> 0xFFEAB308.toInt()
        "RECORDING" -> 0xFFF97316.toInt()
        "LISTENING" -> 0xFF38BDF8.toInt()
        else -> 0xFF94A3B8.toInt()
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

    /**
     * Three sources, merged, de-duplicated:
     * 1. every uri this app ever exported (registry): found even if moved / renamed
     * 2. MediaStore by name pennyvox_*: any folder, any volume
     * 3. app-private files whose export failed
     */
    private fun queryItems(): List<RecItem> {
        val seen = HashSet<String>()
        val items = ArrayList<RecItem>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

        // 1. registry
        for (s in Prefs.known(this)) {
            try {
                contentResolver.query(Uri.parse(s), projection, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        if (seen.add(s)) items.add(cursorItem(c, Uri.parse(s)))
                    } else {
                        Prefs.removeKnown(this, s)         // deleted outside app
                    }
                }
            } catch (_: Exception) {}
        }

        // 2. name scan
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

        // 3. private leftovers; .json sidecars are not recordings
        File(getExternalFilesDir(null), "recordings")
            .listFiles { f -> f.isFile && f.extension != "json" && f.length() > 0 }
            ?.forEach { f ->
                if (items.none { it.name == f.name }) {
                    items.add(
                        RecItem(
                            uri = Uri.fromFile(f), name = f.name, sizeKb = f.length() / 1024,
                            dateMs = f.lastModified(), durMs = 0,
                            mime = if (f.extension == "m4a") "audio/mp4" else "audio/wav"
                        )
                    )
                }
            }

        items.sortByDescending { it.dateMs }
        return items
    }

    private fun renderList(items: List<RecItem>) {
        if (playingUri != null && items.none { it.uri == playingUri }) stopPlayback()
        active = null                       // views are rebuilt; buildRow rebinds the playing one
        listBox.removeAllViews()
        if (items.isEmpty()) {
            listBox.addView(tvEmpty)
            return
        }
        items.forEach { listBox.addView(buildRow(it)) }
    }

    private fun buildRow(item: RecItem): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg(0x14FFFFFF, 16, stroke = 0x22FFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        // full width text: name and details wrap onto as many lines as needed
        val name = TextView(this).apply {
            text = item.name
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        }
        val sub = TextView(this).apply {
            val date = SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()).format(Date(item.dateMs))
            val ext = item.name.substringAfterLast('.', "").uppercase()
            text = buildString {
                append(date).append("  •  ").append(fmtSize(item.sizeKb))
                if (item.durMs > 0) append("  •  ").append(fmtMs(item.durMs))
                if (ext.isNotEmpty()) append("  •  ").append(ext)
            }
            setTextColor(0xFF94A3B8.toInt())
            textSize = 11f
        }

        val playBtn = pill("Play", 0xFF22C55E.toInt())
        val delBtn = pill("Delete", 0xFFEF4444.toInt()).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
        }
        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            addView(playBtn)
            addView(delBtn)
        }

        val seek = SeekBar(this).apply {
            val green = ColorStateList.valueOf(0xFF22C55E.toInt())
            progressTintList = green
            thumbTintList = green
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val time = TextView(this).apply {
            setTextColor(0xFF94A3B8.toInt())
            textSize = 11f
            text = "0:00 / ${fmtMs(item.durMs)}"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            addView(seek)
            addView(time)
        }
        val rv = RowViews(playBtn, box, seek, time)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                player?.seekTo(p)
                time.put("${fmtMs(p.toLong())} / ${fmtMs(player?.duration?.toLong() ?: 0L)}")
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) { seeking = false }
        })
        playBtn.setOnClickListener { togglePlay(item, rv) }
        delBtn.setOnClickListener { confirmDelete(item) }

        row.addView(name)
        row.addView(sub)
        row.addView(btns)
        row.addView(box)

        val mp = player
        if (mp != null && playingUri == item.uri) {       // list reloaded while playing: rebind
            active = rv
            box.visibility = View.VISIBLE
            seek.max = mp.duration.coerceAtLeast(1)
            playBtn.text = if (mp.isPlaying) "Pause" else "Play"
        }
        return row
    }

    // ------------------------------------------------------------------ playback

    private fun togglePlay(item: RecItem, rv: RowViews) {
        if (Status.running) {
            toast("Stop recording first, mic would hear playback")
            return
        }
        val cur = player
        if (cur != null && playingUri == item.uri) {       // same item: pause / resume
            try {
                if (cur.isPlaying) { cur.pause(); rv.btn.text = "Play" }
                else { cur.start(); rv.btn.text = "Pause" }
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
                // MediaPlayer runs in another process and cannot open Android/data paths: pass an fd we opened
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
        rv.box.visibility = View.VISIBLE
        rv.seek.max = mp.duration.coerceAtLeast(1)
        rv.seek.progress = 0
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
        if (playingUri == item.uri) stopPlayback()        // release file before delete
        try {
            if (item.uri.scheme == "file") {
                val f = File(item.uri.path!!)
                f.delete()
                File(f.parentFile, f.nameWithoutExtension + ".json").delete()
            } else {
                contentResolver.delete(item.uri, null, null)
                deleteSidecar(item.name)
            }
            Prefs.removeKnown(this, item.uri.toString())
            toast("Deleted")
            loadRecordings()
        } catch (e: RecoverableSecurityException) {       // file made by another install: ask user
            pendingDelete = item
            startIntentSenderForResult(e.userAction.actionIntent.intentSender, reqDelete, null, 0, 0, 0)
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= 30) {            // Android 11+: system delete dialog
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
