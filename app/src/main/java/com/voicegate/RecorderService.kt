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
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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
    @Volatile var liveSensitivity = -1      // >= 0 triggers live SpeechGate update
    @Volatile var segments = 0
    @Volatile var recordedMs = 0L
    @Volatile var micTaken = false
    @Volatile var lastExport = ""
    @Volatile var activeBaseName: String? = null
}

object Cfg {
    const val SAMPLE_RATE = 16000
    const val FRAME_MS = 32                   // 512 samples @ 16 kHz
    const val PRE_ROLL_FRAMES = 20            // 640 ms before trigger (covers 256 ms confirm window)
    const val TAIL_FRAMES = 8                 // 256 ms of silence kept after speech
    const val VAD_RESET_FRAMES = 1875         // reset VAD state every ~60 s of quiet listening
    const val ROTATE_MS = 30L * 60 * 1000     // new file every 30 min of recorded audio
    const val MIN_FREE_BYTES = 50L * 1024 * 1024
    const val FRAME_POOL_SIZE = 256           // ~8 s of pooled 512-sample frames
    const val MAX_REC_RETRIES = 3             // bounded retries for transient mic/codec errors
}

class RecorderService : Service() {

    companion object {
        const val ACTION_STOP = "com.voicegate.STOP"
        const val CHANNEL = "voicegate_status"
        const val ALERT_CHANNEL = "voicegate_alerts"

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
            nm.createNotificationChannel(
                NotificationChannel(ALERT_CHANNEL, "Penny Vox alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setShowBadge(true)
                }
            )
        }

        private const val NOTIF_ID = 1
        private const val NOTIF_ALERT_ID = 2
        private const val WAKELOCK_TIMEOUT_MS = 12L * 60 * 60 * 1000L // 12 h safety cap
    }

    /** Commands passed from Stage A (Capture/VAD) -> Stage B (Encoder/Writer). */
    private sealed class WriteCmd {
        class BeginSeg(val wallStart: Long, val preRollFrames: Int) : WriteCmd()
        class Frame(val pcm: ShortArray, val voiced: Boolean) : WriteCmd()
        object EndSeg : WriteCmd()
        object Rotate : WriteCmd()
        object Shutdown : WriteCmd()
    }

    /** Completed recording handed from Stage B -> Stage C (Finalizer/Exporter). */
    private class ExportJob(
        val mediaFile: File,
        val jsonlFile: File,
        val isAac: Boolean,
        val frameCount: Long,
        val segCount: Int
    )

    private var captureThread: Thread? = null
    @Volatile private var userStop = false
    @Volatile private var stopRequested = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifKey = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            userStop = true
            stopRequested = true
            Prefs.setWant(this, false)
            if (captureThread == null) {
                Status.running = false
                Status.activeBaseName = null
                releaseDnd()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (intent == null && !Prefs.want(this)) { // system restart, but user had stopped
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIF_ID, buildNotification("STARTING"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) { // Android 12+ may block mic FGS start from background
            Prefs.setWant(this, false)
            postAlertNotification(
                "Recording stopped unexpectedly",
                "Android blocked microphone restart in the background. Tap to open Penny Vox."
            )
            stopSelf()
            return START_NOT_STICKY
        }

        // Clear any previous unexpected-stop alert now that we are actively starting
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_ALERT_ID) }
        Prefs.setWant(this, true)

        if (captureThread == null) {
            userStop = false
            stopRequested = false
            Status.running = true
            Status.state = "STARTING"
            enableDnd()
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voicegate:rec").apply {
                acquire(WAKELOCK_TIMEOUT_MS)
            }
            captureThread = Thread({ runPipeline() }, "voicegate-capture").also {
                it.priority = Thread.MAX_PRIORITY - 1
                it.start()
            }
        }
        return START_STICKY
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
        userStop = true
        stopRequested = true
        super.onDestroy()
    }

    // ------------------------------------------------------------------ DND

    private fun enableDnd() {
        if (!Prefs.dndWhileRecording(this)) return
        val prev = DndController.enable(this)
        if (prev != null) Prefs.setDndPrev(this, prev)
    }

    private fun releaseDnd() {
        val prev = Prefs.dndPrev(this)
        if (prev != -1) {
            DndController.restore(this, prev)
            Prefs.setDndPrev(this, -1)
        }
    }

    // ------------------------------------------------------------------ 3-stage pipeline

    private fun runPipeline() {
        val codec = Prefs.codec(this)
        val bitrate = Prefs.bitrateKbps(this)
        val sensitivity = Prefs.sensitivity(this)
        val recDir = File(getExternalFilesDir(null), "recordings").apply { mkdirs() }

        // Scoped per pipeline run so restarting the service never hits a shut-down executor
        val exporter: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "voicegate-export").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }

        // Fixed pool of reusable frames (zero per-frame heap allocation)
        val pool = ArrayBlockingQueue<ShortArray>(Cfg.FRAME_POOL_SIZE)
        repeat(Cfg.FRAME_POOL_SIZE) { pool.offer(ShortArray(SileroVad.FRAME)) }

        val writeQueue = LinkedBlockingQueue<WriteCmd>(Cfg.FRAME_POOL_SIZE * 2)
        val writerThread = Thread({ runWriter(recDir, codec, bitrate, pool, writeQueue, exporter) }, "voicegate-writer").also {
            it.start()
        }

        // Sweep any orphaned files left over from a previous crash on the background exporter
        exporter.submit { recoverOrphans(recDir) }

        var vad: SileroVad? = null
        Status.segments = 0
        Status.recordedMs = 0
        Status.micTaken = false
        Status.liveSensitivity = -1

        var fatalError: String? = null
        try {
            vad = SileroVad(this)
            val gate = SpeechGate(sensitivity)
            Status.startThreshold = gate.startThreshold
            val hp = HighPass()
            val ring = PreRollBuffer(Cfg.PRE_ROLL_FRAMES, SileroVad.FRAME)
            val pending = ArrayDeque<Pair<ShortArray, Boolean>>()

            val rawFrame = ShortArray(SileroVad.FRAME)
            val filtFloat = FloatArray(SileroVad.FRAME)
            val filtShort = ShortArray(SileroVad.FRAME)

            var retries = 0
            while (!stopRequested) {
                var rec: AudioRecord? = null
                var callback: AudioManager.AudioRecordingCallback? = null
                try {
                    val r = createRecorder()
                    if (r == null) {
                        if (++retries <= Cfg.MAX_REC_RETRIES && !stopRequested) {
                            Status.state = "STARTING"
                            Thread.sleep(500L * retries)
                            continue
                        }
                        fatalError = "ERROR: mic init failed"
                        break
                    }
                    rec = r
                    callback = object : AudioManager.AudioRecordingCallback() {
                        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                            Status.micTaken = configs.any {
                                it.clientAudioSessionId == r.audioSessionId && it.isClientSilenced
                            }
                        }
                    }
                    r.registerAudioRecordingCallback(mainExecutor, callback)
                    r.startRecording()
                    retries = 0
                    Status.state = "LISTENING"

                    var listenFrames = 0
                    var checkFrames = 0
                    var segFramesWritten = 0L

                    while (!stopRequested) {
                        var got = 0
                        while (got < SileroVad.FRAME && !stopRequested) {
                            val n = r.read(rawFrame, got, SileroVad.FRAME - got)
                            if (n < 0) {
                                throw IOException("mic read error $n")
                            }
                            got += n
                        }
                        if (got < SileroVad.FRAME) break

                        // Apply live sensitivity updates immediately while recording
                        val liveSens = Status.liveSensitivity
                        if (liveSens >= 0) {
                            Status.liveSensitivity = -1
                            gate.updateSensitivity(liveSens)
                            Status.startThreshold = gate.startThreshold
                        }

                        // Single-pass 80 Hz high-pass: feeds BOTH VAD and encoder/AutoGain
                        hp.processToShort(rawFrame, filtFloat, filtShort)
                        val db = rmsDbF(filtFloat)
                        Status.db = db
                        syncNotif()

                        if (Status.micTaken) {
                            if (gate.recording) {
                                flushTail(pending, pool, writeQueue)
                                writeQueue.offer(WriteCmd.EndSeg)
                            }
                            gate.reset(); vad.reset(); hp.reset(); ring.clear()
                            drainPendingToPool(pending, pool)
                            Status.prob = 0f
                            Status.state = "LISTENING"
                            continue
                        }

                        val p = vad.process(filtFloat)
                        Status.prob = p

                        when (gate.process(p, db)) {
                            SpeechGate.Event.START -> {
                                ring.add(filtShort)
                                val preCount = ring.count
                                val wallStart = System.currentTimeMillis() - preCount.toLong() * Cfg.FRAME_MS
                                writeQueue.offer(WriteCmd.BeginSeg(wallStart, preCount))
                                ring.drain { f ->
                                    // Mark pre-roll unvoiced so AutoGain doesn't pump ambient room noise
                                    if (enqueueFrame(f, false, pool, writeQueue)) {
                                        segFramesWritten++
                                    }
                                }
                                drainPendingToPool(pending, pool)
                                Status.state = "RECORDING"
                            }
                            SpeechGate.Event.END -> {
                                val slot = borrowFrame(pool, filtShort)
                                pending.addLast(slot to gate.lastFrameVoiced)
                                segFramesWritten += flushTail(pending, pool, writeQueue)
                                writeQueue.offer(WriteCmd.EndSeg)
                                ring.clear(); vad.reset(); listenFrames = 0
                                Status.state = "LISTENING"
                            }
                            SpeechGate.Event.NONE -> {
                                if (gate.recording) {
                                    if (gate.inSilence) {
                                        val slot = borrowFrame(pool, filtShort)
                                        pending.addLast(slot to gate.lastFrameVoiced)
                                    } else {
                                        segFramesWritten += flushAll(pending, pool, writeQueue)
                                        if (enqueueFrame(filtShort, gate.lastFrameVoiced, pool, writeQueue)) {
                                            segFramesWritten++
                                        }
                                    }
                                } else {
                                    ring.add(filtShort)
                                    if (++listenFrames >= Cfg.VAD_RESET_FRAMES && gate.smooth < 0.1f) {
                                        vad.reset(); listenFrames = 0
                                    }
                                }
                            }
                        }

                        // Gapless rotation with hard cap even during continuous speech
                        if (segFramesWritten * Cfg.FRAME_MS >= Cfg.ROTATE_MS) {
                            if (gate.recording) {
                                flushAll(pending, pool, writeQueue)
                                writeQueue.offer(WriteCmd.EndSeg)
                                writeQueue.offer(WriteCmd.Rotate)
                                writeQueue.offer(WriteCmd.BeginSeg(System.currentTimeMillis(), 0))
                            } else {
                                writeQueue.offer(WriteCmd.Rotate)
                            }
                            segFramesWritten = 0L
                        }

                        if (++checkFrames >= 940) { // ~30 s
                            checkFrames = 0
                            if (recDir.usableSpace < Cfg.MIN_FREE_BYTES) {
                                fatalError = "ERROR: storage almost full"
                                stopRequested = true
                            }
                        }
                    }

                    if (gate.recording) {
                        flushTail(pending, pool, writeQueue)
                        writeQueue.offer(WriteCmd.EndSeg)
                    }
                    break
                } catch (e: IOException) {
                    if (gate.recording) {
                        flushTail(pending, pool, writeQueue)
                        writeQueue.offer(WriteCmd.EndSeg)
                    }
                    gate.reset(); vad.reset(); hp.reset(); ring.clear()
                    drainPendingToPool(pending, pool)

                    if (!stopRequested && ++retries <= Cfg.MAX_REC_RETRIES) {
                        Status.state = "STARTING"
                        runCatching { Thread.sleep(400L * retries) }
                    } else {
                        fatalError = "ERROR: ${e.message ?: "mic failure"}"
                        break
                    }
                } finally {
                    callback?.let { cb -> runCatching { rec?.unregisterAudioRecordingCallback(cb) } }
                    runCatching { rec?.stop() }
                    runCatching { rec?.release() }
                }
            }
        } catch (t: Throwable) {
            fatalError = "ERROR: ${t.javaClass.simpleName} ${t.message}"
        } finally {
            Status.state = fatalError ?: "SAVING"
            runCatching { vad?.close() }

            // Drain Stage B writer cleanly BEFORE shutting down exporter
            writeQueue.offer(WriteCmd.Shutdown)
            runCatching { writerThread.join() }

            // Allow Stage C exporter to finish active export (bounded timeout)
            exporter.shutdown()
            runCatching { exporter.awaitTermination(30, TimeUnit.SECONDS) }

            Status.activeBaseName = null

            // Only clear `want` if user explicitly stopped or fatal error cannot be retried
            if (userStop || fatalError != null) {
                Prefs.setWant(this, false)
            }

            if (fatalError != null && !userStop) {
                postAlertNotification("Penny Vox stopped", fatalError!!)
            }

            if (fatalError == null) Status.state = "IDLE"
            Status.running = false
            Status.prob = 0f
            releaseDnd()
            wakeLock?.let { if (it.isHeld) it.release() }
            captureThread = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun borrowFrame(pool: ArrayBlockingQueue<ShortArray>, src: ShortArray): ShortArray {
        val slot = pool.poll() ?: ShortArray(SileroVad.FRAME)
        System.arraycopy(src, 0, slot, 0, SileroVad.FRAME)
        return slot
    }

    private fun enqueueFrame(
        src: ShortArray,
        voiced: Boolean,
        pool: ArrayBlockingQueue<ShortArray>,
        q: LinkedBlockingQueue<WriteCmd>
    ): Boolean {
        val slot = borrowFrame(pool, src)
        return if (q.offer(WriteCmd.Frame(slot, voiced))) {
            true
        } else {
            // Queue full (extreme disk stall): return slot to pool rather than OOM
            pool.offer(slot)
            false
        }
    }

    private fun flushTail(
        pending: ArrayDeque<Pair<ShortArray, Boolean>>,
        pool: ArrayBlockingQueue<ShortArray>,
        q: LinkedBlockingQueue<WriteCmd>
    ): Long {
        var kept = 0L
        var n = 0
        while (pending.isNotEmpty()) {
            val (slot, voiced) = pending.removeFirst()
            if (n++ < Cfg.TAIL_FRAMES) {
                if (q.offer(WriteCmd.Frame(slot, voiced))) kept++ else pool.offer(slot)
            } else {
                pool.offer(slot)
            }
        }
        return kept
    }

    private fun flushAll(
        pending: ArrayDeque<Pair<ShortArray, Boolean>>,
        pool: ArrayBlockingQueue<ShortArray>,
        q: LinkedBlockingQueue<WriteCmd>
    ): Long {
        var sent = 0L
        while (pending.isNotEmpty()) {
            val (slot, voiced) = pending.removeFirst()
            if (q.offer(WriteCmd.Frame(slot, voiced))) sent++ else pool.offer(slot)
        }
        return sent
    }

    private fun drainPendingToPool(
        pending: ArrayDeque<Pair<ShortArray, Boolean>>,
        pool: ArrayBlockingQueue<ShortArray>
    ) {
        while (pending.isNotEmpty()) pool.offer(pending.removeFirst().first)
    }

    // ------------------------------------------------------------------ Stage B: Encoder & Writer

    private fun newBaseName(): String =
        "pennyvox_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}"

    private fun runWriter(
        dir: File,
        codec: String,
        bitrate: Int,
        pool: ArrayBlockingQueue<ShortArray>,
        q: LinkedBlockingQueue<WriteCmd>,
        exporter: ExecutorService
    ) {
        var base = newBaseName()
        Status.activeBaseName = base
        var out = Output(dir, codec, bitrate, base)

        while (true) {
            val cmd = try {
                q.take()
            } catch (_: InterruptedException) {
                break
            }
            when (cmd) {
                is WriteCmd.BeginSeg -> out.beginSeg(cmd.wallStart)
                is WriteCmd.Frame -> {
                    out.write(cmd.pcm, cmd.voiced)
                    pool.offer(cmd.pcm)
                }
                is WriteCmd.EndSeg -> out.endSeg()
                is WriteCmd.Rotate -> {
                    val job = out.finishForExport()
                    if (job != null) runCatching { exporter.submit { finalizeAndExport(job) } }
                    base = newBaseName()
                    Status.activeBaseName = base
                    out = Output(dir, codec, bitrate, base)
                }
                is WriteCmd.Shutdown -> break
            }
        }

        val finalJob = out.finishForExport()
        Status.activeBaseName = null
        if (finalJob != null) runCatching { exporter.submit { finalizeAndExport(finalJob) } }
    }

    private inner class Output(dir: File, codec: String, bitrate: Int, val baseName: String) {
        private val aac = codec == "aac"
        private val media = File(dir, "$baseName.${if (aac) "aac" else "wav"}")
        private val jsonl = File(dir, "$baseName.jsonl")
        private val encoder: AudioEncoder =
            if (aac) AacEncoder(media, Cfg.SAMPLE_RATE, bitrate) else WavEncoder(media, Cfg.SAMPLE_RATE)
        private val gain = AutoGain()
        private var jsonlWriter: BufferedWriter? = null

        private var curWallStart = 0L
        private var curFileStartMs = 0L
        private var inSeg = false
        private var segCount = 0
        private var frames = 0L
        private var closed = false

        fun write(f: ShortArray, voiced: Boolean) {
            encoder.encode(gain.process(f, voiced))
            frames++
            Status.recordedMs += Cfg.FRAME_MS
        }

        fun beginSeg(wallStart: Long) {
            curWallStart = wallStart
            curFileStartMs = frames * Cfg.FRAME_MS
            inSeg = true
        }

        fun endSeg() {
            if (!inSeg) return
            inSeg = false
            val durMs = frames * Cfg.FRAME_MS - curFileStartMs
            segCount++
            Status.segments += 1
            appendJsonl(curWallStart, curFileStartMs, durMs, segCount)
        }

        private fun appendJsonl(wallStart: Long, fileStartMs: Long, durationMs: Long, index: Int) {
            try {
                val w = jsonlWriter ?: BufferedWriter(FileWriter(jsonl, true)).also { jsonlWriter = it }
                val line = JSONObject().apply {
                    put("index", index)
                    put("fileStartMs", fileStartMs)
                    put("durationMs", durationMs)
                    put("wallStart", wallStart)
                }.toString()
                w.write(line)
                w.newLine()
                w.flush()
            } catch (_: Exception) {}
        }

        fun finishForExport(): ExportJob? {
            if (closed) return null
            closed = true
            endSeg()
            runCatching { jsonlWriter?.flush() }
            runCatching { jsonlWriter?.close() }
            runCatching { encoder.finish() }

            return if (segCount > 0 && frames > 0 && media.length() > 0) {
                ExportJob(media, jsonl, aac, frames, segCount)
            } else {
                runCatching { media.delete() }
                runCatching { jsonl.delete() }
                null
            }
        }
    }

    // ------------------------------------------------------------------ Stage C: Finalizer, Export & Recovery

    private fun finalizeAndExport(job: ExportJob) {
        val dir = job.mediaFile.parentFile ?: return
        val base = job.mediaFile.nameWithoutExtension

        val exportMedia: File
        val exportMime: String
        if (job.isAac) {
            val m4a = File(dir, "$base.m4a")
            val ok = AacEncoder.remuxAdtsToM4a(job.mediaFile, m4a)
            if (ok && m4a.length() > 0) {
                runCatching { job.mediaFile.delete() }
                exportMedia = m4a
                exportMime = "audio/mp4"
            } else {
                // Fallback: export raw ADTS .aac if remux somehow fails so audio is never lost
                exportMedia = job.mediaFile
                exportMime = "audio/aac"
            }
        } else {
            exportMedia = job.mediaFile
            exportMime = "audio/wav"
        }

        val finalJson = File(dir, "$base.json")
        val hasJson = convertJsonlToJson(job.jsonlFile, finalJson, exportMedia.name)

        if (export(exportMedia, exportMime, true)) {
            Status.lastExport = exportMedia.name
            runCatching { exportMedia.delete() }
        }
        if (hasJson && export(finalJson, "application/json", false)) {
            runCatching { finalJson.delete() }
            runCatching { job.jsonlFile.delete() }
        }
    }

    /**
     * Sweeps private staging dir for orphaned .aac / .wav / .jsonl files left by a previous crash,
     * repairs headers or remuxes ADTS -> M4A, and exports them to MediaStore.
     */
    private fun recoverOrphans(dir: File) {
        val files = dir.listFiles() ?: return
        val active = Status.activeBaseName
        val bases = files
            .filter { it.isFile && it.extension in setOf("aac", "wav") && it.length() > 64 }
            .map { it.nameWithoutExtension }
            .filter { it != active }
            .distinct()

        for (base in bases) {
            val aac = File(dir, "$base.aac")
            val wav = File(dir, "$base.wav")
            val jsonl = File(dir, "$base.jsonl")
            if (aac.exists()) {
                val job = ExportJob(aac, jsonl, isAac = true, frameCount = 1, segCount = 1)
                finalizeAndExport(job)
            } else if (wav.exists()) {
                if (WavWriter.repairHeader(wav, Cfg.SAMPLE_RATE)) {
                    val job = ExportJob(wav, jsonl, isAac = false, frameCount = 1, segCount = 1)
                    finalizeAndExport(job)
                }
            }
        }
    }

    private fun convertJsonlToJson(jsonl: File, outJson: File, mediaName: String): Boolean {
        if (!jsonl.exists() || jsonl.length() == 0L) return false
        return try {
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
            val arr = JSONArray()
            jsonl.forEachLine { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    val o = JSONObject(trimmed)
                    arr.put(JSONObject().apply {
                        put("index", o.optInt("index", arr.length() + 1))
                        put("fileStartMs", o.optLong("fileStartMs", 0L))
                        put("durationMs", o.optLong("durationMs", 0L))
                        put("wallClockStart", iso.format(Date(o.optLong("wallStart", System.currentTimeMillis()))))
                    })
                }
            }
            if (arr.length() == 0) return false
            val root = JSONObject().apply {
                put("media", mediaName)
                put("sampleRate", Cfg.SAMPLE_RATE)
                put("segments", arr)
            }
            outJson.writeText(root.toString(2))
            true
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------ helpers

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

    private fun rmsDbF(f: FloatArray): Float {
        var sum = 0.0
        for (s in f) sum += s.toDouble() * s
        val rms = sqrt(sum / f.size)
        return if (rms < 1e-5) -100f else (20 * log10(rms)).toFloat()
    }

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

    private fun postAlertNotification(title: String, message: String) {
        runCatching {
            ensureChannel(this)
            val open = PendingIntent.getActivity(
                this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, ALERT_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_voicegate)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(NOTIF_ALERT_ID, n)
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