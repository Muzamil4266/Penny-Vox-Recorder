package com.voicegate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.util.TypedValue
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/** Live values read by UI. */
object Status {
    @Volatile var running = false
    @Volatile var state = "IDLE"            // IDLE STARTING LISTENING RECORDING SAVING ERROR:...
    @Volatile var prob = 0f
    @Volatile var db = -100f
    @Volatile var startThreshold = 0.55f
    @Volatile var segments = 0
    @Volatile var recordedMs = 0L
    @Volatile var micTaken = false
    @Volatile var lastExport = ""
}

object Cfg {
    const val SAMPLE_RATE = 16000
    const val FRAME_MS = 32                   // 512 samples @ 16 kHz
    const val PRE_ROLL_FRAMES = 20            // 640 ms before trigger (covers 256 ms confirm window)
    const val TAIL_FRAMES = 8                 // 256 ms of silence kept after speech
    const val VAD_RESET_FRAMES = 1875         // reset VAD state every ~60 s of listening
    const val ROTATE_MS = 30L * 60 * 1000     // new file every 30 min of recorded audio
    const val MIN_FREE_BYTES = 50L * 1024 * 1024
}

class RecorderService : Service() {

    companion object {
        const val ACTION_STOP = "com.voicegate.STOP"
        const val CHANNEL = "voicegate_status"

        /** DEFAULT importance, no sound / vibration: OEM lock screens hide LOW ("silent") notifications. */
        fun ensureChannel(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Penny Vox live status", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                }
            )
        }
        private const val NOTIF_ID = 1
    }

    private var worker: Thread? = null
    @Volatile private var stopRequested = false   // loop exit flag. Status.running stays true until file is saved
    private var wakeLock: PowerManager.WakeLock? = null

    private var lastNotifKey = ""

    private class Seg(val wallStart: Long, val fileStartMs: Long, var durationMs: Long = 0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRequested = true
            Prefs.setWant(this, false)
            if (worker == null) {
                Status.running = false
                releaseDnd()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (intent == null && !Prefs.want(this)) {        // system restart, but user had stopped
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIF_ID, buildNotification("STARTING"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {                          // Android may block mic start from background
            Prefs.setWant(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        Prefs.setWant(this, true)                         // survives kill: used for auto-restart
        if (worker == null) {
            stopRequested = false
            Status.running = true
            Status.state = "STARTING"
            enableDnd()
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voicegate:rec").apply { acquire() }
            worker = Thread({ loop() }, "voicegate-loop").also { it.start() }
        }
        return START_STICKY                               // system restarts service if it is killed
    }

    /** Lock screen status: updates on pause <-> recording flips, segment count, each minute. */
    private fun syncNotif() {
        val st = Status.state
        val key = "$st|${Status.segments}|${Status.recordedMs / 60000}"
        if (key == lastNotifKey) return
        lastNotifKey = key
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(st))
        }
    }

    override fun onDestroy() {
        stopRequested = true
        super.onDestroy()
    }

    // ------------------------------------------------------------------ DND

    private fun enableDnd() {
        if (!Prefs.dndWhileRecording(this)) return
        val prev = DndController.enable(this)
        if (prev != null) Prefs.setDndPrev(this, prev)   // persisted: survives process kill
    }

    private fun releaseDnd() {
        val prev = Prefs.dndPrev(this)
        if (prev != -1) {
            DndController.restore(this, prev)
            Prefs.setDndPrev(this, -1)
        }
    }

    // ------------------------------------------------------------------ main loop

    private fun loop() {
        val codec = Prefs.codec(this)
        val bitrate = Prefs.bitrateKbps(this)
        val recDir = File(getExternalFilesDir(null), "recordings").apply { mkdirs() }

        var vad: SileroVad? = null
        var rec: AudioRecord? = null
        var out: Output? = null

        Status.segments = 0
        Status.recordedMs = 0
        Status.micTaken = false

        try {
            vad = SileroVad(this)
            val r = createRecorder()
            if (r == null) {
                Status.state = "ERROR: mic init failed"
                return
            }
            rec = r
            r.registerAudioRecordingCallback(mainExecutor, object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                    Status.micTaken = configs.any {
                        it.clientAudioSessionId == r.audioSessionId && it.isClientSilenced
                    }
                }
            })

            val gate = SpeechGate(Prefs.sensitivity(this))
            Status.startThreshold = gate.startThreshold
            val hp = HighPass()
            val ring = PreRollBuffer(Cfg.PRE_ROLL_FRAMES, SileroVad.FRAME)
            val pending = ArrayDeque<ShortArray>()      // silence frames held back, tail-trimmed on END
            val frame = ShortArray(SileroVad.FRAME)
            val filt = FloatArray(SileroVad.FRAME)
            var o = Output(recDir, codec, bitrate).also { out = it }
            var listenFrames = 0
            var checkFrames = 0

            r.startRecording()
            Status.state = "LISTENING"

            while (!stopRequested) {
                var got = 0
                while (got < SileroVad.FRAME && !stopRequested) {
                    val n = r.read(frame, got, SileroVad.FRAME - got)
                    if (n < 0) {
                        Status.state = "ERROR: mic read $n"
                        stopRequested = true
                        break
                    }
                    got += n
                }
                if (got < SileroVad.FRAME) break

                Status.db = rmsDb(frame)
                syncNotif()

                if (Status.micTaken) {                  // other app holds mic: frames are zeros
                    if (gate.recording) { flushTail(pending, o); o.endSeg() }
                    gate.reset(); vad.reset(); hp.reset(); ring.clear(); pending.clear()
                    Status.prob = 0f
                    Status.state = "LISTENING"
                    continue
                }

                hp.process(frame, filt)
                val p = vad.process(filt)
                Status.prob = p

                when (gate.process(p, rmsDbF(filt))) {
                    SpeechGate.Event.START -> {
                        ring.add(frame)                  // current frame is part of the onset
                        o.beginSeg(ring.count)
                        ring.drain { o.write(it) }       // pre-roll first
                        pending.clear()
                        Status.state = "RECORDING"
                    }
                    SpeechGate.Event.END -> {
                        pending.addLast(frame.copyOf())
                        flushTail(pending, o)            // keep 256 ms, drop rest of silence
                        o.endSeg()
                        ring.clear(); vad.reset(); listenFrames = 0
                        Status.state = "LISTENING"
                    }
                    SpeechGate.Event.NONE -> {
                        if (gate.recording) {
                            if (gate.inSilence) pending.addLast(frame.copyOf())
                            else { flushAll(pending, o); o.write(frame) }
                        } else {
                            ring.add(frame)
                            if (++listenFrames >= Cfg.VAD_RESET_FRAMES) { vad.reset(); listenFrames = 0 }
                        }
                    }
                }

                if (!gate.recording && o.durationMs >= Cfg.ROTATE_MS) {
                    o.close()
                    o = Output(recDir, codec, bitrate).also { out = it }
                }
                if (++checkFrames >= 940) {              // ~30 s
                    checkFrames = 0
                    if (recDir.usableSpace < Cfg.MIN_FREE_BYTES) {
                        Status.state = "ERROR: storage almost full"
                        stopRequested = true
                    }
                }
            }
            if (gate.recording) { flushTail(pending, o); o.endSeg() }
        } catch (t: Throwable) {
            Status.state = "ERROR: ${t.javaClass.simpleName} ${t.message}"
        } finally {
            if (!Status.state.startsWith("ERROR")) Status.state = "SAVING"
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            runCatching { vad?.close() }
            runCatching { out?.close() }
            if (!Status.state.startsWith("ERROR")) Status.state = "IDLE"
            Status.running = false
            Status.prob = 0f
            Prefs.setWant(this, false)
            releaseDnd()
            wakeLock?.let { if (it.isHeld) it.release() }
            worker = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun flushTail(pending: ArrayDeque<ShortArray>, o: Output) {
        var n = 0
        while (pending.isNotEmpty()) {
            val f = pending.removeFirst()
            if (n++ < Cfg.TAIL_FRAMES) o.write(f)
        }
    }

    private fun flushAll(pending: ArrayDeque<ShortArray>, o: Output) {
        while (pending.isNotEmpty()) o.write(pending.removeFirst())
    }

    /** VOICE_RECOGNITION first, plain MIC fallback. */
    private fun createRecorder(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            Cfg.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val size = max(minBuf, SileroVad.FRAME * 2 * 16)
        for (src in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            try {
                val r = AudioRecord(
                    src, Cfg.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, size
                )
                if (r.state == AudioRecord.STATE_INITIALIZED) return r
                r.release()
            } catch (_: Exception) {}
        }
        return null
    }

    // ------------------------------------------------------------------ output file

    /** One media file + one JSON sidecar. Exported to MediaStore on close. Saved ONLY if it has speech segment. */
    private inner class Output(dir: File, codec: String, bitrate: Int) {
        private val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        private val aac = codec == "aac"
        private val media = File(dir, "pennyvox_$stamp.${if (aac) "m4a" else "wav"}")
        private val json = File(dir, "pennyvox_$stamp.json")
        private val encoder: AudioEncoder =
            if (aac) AacEncoder(media, Cfg.SAMPLE_RATE, bitrate) else WavEncoder(media, Cfg.SAMPLE_RATE)
        private val gain = AutoGain()
        private val segs = ArrayList<Seg>()
        private var cur: Seg? = null
        private var frames = 0L
        private var closed = false

        val durationMs: Long get() = frames * Cfg.FRAME_MS

        fun write(f: ShortArray) {
            encoder.encode(gain.process(f))          // louder, limited, no clipping
            frames++
            Status.recordedMs += Cfg.FRAME_MS
        }

        fun beginSeg(preRollFrames: Int) {
            cur = Seg(
                wallStart = System.currentTimeMillis() - preRollFrames.toLong() * Cfg.FRAME_MS,
                fileStartMs = frames * Cfg.FRAME_MS
            )
        }

        fun endSeg() {
            cur?.let {
                it.durationMs = frames * Cfg.FRAME_MS - it.fileStartMs
                segs.add(it)
                Status.segments += 1
            }
            cur = null
        }

        fun close() {
            if (closed) return
            closed = true
            endSeg()
            runCatching { encoder.finish() }
            if (segs.isNotEmpty() && frames > 0 && media.length() > 0) {
                writeJson(json, media.name, segs)
                if (export(media, encoder.mimeType, true)) {
                    Status.lastExport = media.name
                    media.delete()
                }
                if (export(json, "application/json", false)) json.delete()
            } else {
                media.delete()                       // no human speech: nothing saved
                json.delete()
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun rmsDb(f: ShortArray): Float {
        var sum = 0.0
        for (s in f) sum += s.toDouble() * s
        return toDb(sqrt(sum / f.size) / 32768.0)
    }

    private fun rmsDbF(f: FloatArray): Float {
        var sum = 0.0
        for (s in f) sum += s.toDouble() * s
        return toDb(sqrt(sum / f.size))
    }

    private fun toDb(rms: Double): Float = if (rms < 1e-5) -100f else (20 * log10(rms)).toFloat()

    private fun writeJson(file: File, mediaName: String, segs: List<Seg>) {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
        val arr = JSONArray()
        segs.forEachIndexed { i, s ->
            arr.put(JSONObject().apply {
                put("index", i + 1)
                put("fileStartMs", s.fileStartMs)
                put("durationMs", s.durationMs)
                put("wallClockStart", iso.format(Date(s.wallStart)))
            })
        }
        val root = JSONObject().apply {
            put("media", mediaName)
            put("sampleRate", Cfg.SAMPLE_RATE)
            put("segments", arr)
        }
        file.writeText(root.toString(2))
    }

    /** Copy to public storage. Half-written MediaStore row is removed on failure. Audio uri saved in app registry. */
    private fun export(file: File, mime: String, isAudio: Boolean): Boolean {
        var uri: Uri? = null
        return try {
            val collection = if (isAudio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    if (isAudio) "Music/Penny Vox Recorder" else "Download/Penny Vox Recorder"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val u = contentResolver.insert(collection, values) ?: return false
            uri = u
            contentResolver.openOutputStream(u)?.use { os ->
                file.inputStream().use { it.copyTo(os) }
            } ?: throw IOException("no output stream")
            contentResolver.update(
                u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null
            )
            if (isAudio) Prefs.addKnown(this, u.toString())
            true
        } catch (_: Exception) {
            uri?.let { runCatching { contentResolver.delete(it, null, null) } }
            false
        }
    }

    private fun buildNotification(state: String): Notification {
        ensureChannel(this)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val recording = state == "RECORDING"
        val title = when {
            recording -> "\u25CF Recording human speech"
            state == "STARTING" -> "Starting..."
            state == "SAVING" -> "Saving..."
            state.startsWith("ERROR") -> "Error"
            else -> "\u23F8 Paused: listening for speech"
        }
        val secs = Status.recordedMs / 1000
        val detail = if (state.startsWith("ERROR")) state
        else "Segments ${Status.segments}  \u2022  Saved ${secs / 60}:${"%02d".format(secs % 60)}"

        // tiny text so nothing is cut: 12 sp title, 10 sp details, wraps instead of "..."
        val rv = RemoteViews(packageName, R.layout.notification_status).apply {
            setTextViewText(R.id.n_title, title)
            setTextViewTextSize(R.id.n_title, TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextViewText(R.id.n_text, detail)
            setTextViewTextSize(R.id.n_text, TypedValue.COMPLEX_UNIT_SP, 10f)
        }

        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_voicegate)
            .setLargeIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(rv)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setColor(if (recording) 0xFFF97316.toInt() else 0xFF38BDF8.toInt())
            .setColorized(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop", stop
                ).build()
            )
            .build()
    }
}
