package com.usbmic.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

class UsbMicService : Service() {

    enum class MicSource(val audioSource: Int, val label: String) {
        VOICE(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "Голос (шумоподавление)"),
        STANDARD(MediaRecorder.AudioSource.MIC, "Обычный микрофон"),
        RAW(MediaRecorder.AudioSource.UNPROCESSED, "Чистый (RAW)")
    }

    data class MicState(
        val isRunning: Boolean = false,
        val isStarting: Boolean = false,
        val isMuted: Boolean = false,
        val gainDb: Float = 0f,
        val source: MicSource = MicSource.VOICE,
        val keepAdb: Boolean = false,
        val cardIndex: Int = -1,
        val levelPercent: Int = 0,
        val statusText: String = "Выключен",
        val errorText: String? = null
    )

    companion object {
        const val ACTION_START = "com.usbmic.app.ACTION_START"
        const val ACTION_STOP = "com.usbmic.app.ACTION_STOP"
        const val ACTION_TOGGLE_MUTE = "com.usbmic.app.ACTION_TOGGLE_MUTE"
        const val ACTION_UPDATE_CONFIG = "com.usbmic.app.ACTION_UPDATE_CONFIG"

        const val EXTRA_GAIN_DB = "gain_db"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_KEEP_ADB = "keep_adb"

        private const val CHANNEL_ID = "usb_mic_channel"
        private const val NOTIF_ID = 1001
        private const val SAMPLE_RATE = 48000
        private const val PERIOD_FRAMES = 480 // 10 ms at 48 kHz

        @Volatile
        var currentState: MicState = MicState()
            private set

        private val listeners = mutableSetOf<(MicState) -> Unit>()

        fun addListener(listener: (MicState) -> Unit) {
            synchronized(listeners) { listeners.add(listener) }
            listener(currentState)
        }

        fun removeListener(listener: (MicState) -> Unit) {
            synchronized(listeners) { listeners.remove(listener) }
        }

        private fun updateState(transform: (MicState) -> MicState) {
            val newState = transform(currentState)
            currentState = newState
            val snapshot = synchronized(listeners) { listeners.toList() }
            snapshot.forEach { it(newState) }
        }
    }

    private val running = AtomicBoolean(false)
    @Volatile private var muted = false
    @Volatile private var gainMultiplier = 1.0f
    @Volatile private var currentSource = MicSource.VOICE
    @Volatile private var keepAdb = false
    @Volatile private var restartRequested = false

    private var workerThread: Thread? = null
    private var sinkProcess: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!running.get()) return
            if (intent?.action == "android.hardware.usb.action.USB_STATE") {
                val connected = intent.getBooleanExtra("connected", false)
                if (connected) {
                    // If Android reset the USB gadget when cable was plugged in, re-apply UAC2
                    Thread {
                        Thread.sleep(600)
                        if (running.get() && !UsbGadgetManager.isUac2Active()) {
                            restartRequested = true
                            destroySinkProcess()
                        }
                    }.start()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter("android.hardware.usb.action.USB_STATE")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val gainDb = intent.getFloatExtra(EXTRA_GAIN_DB, currentState.gainDb)
                val sourceName = intent.getStringExtra(EXTRA_SOURCE) ?: currentState.source.name
                val source = runCatching { MicSource.valueOf(sourceName) }.getOrDefault(MicSource.VOICE)
                val adb = intent.getBooleanExtra(EXTRA_KEEP_ADB, currentState.keepAdb)

                gainMultiplier = 10.0.pow(gainDb / 20.0).toFloat()
                currentSource = source
                keepAdb = adb
                muted = false

                updateState {
                    it.copy(
                        gainDb = gainDb,
                        source = source,
                        keepAdb = adb,
                        isMuted = false,
                        errorText = null
                    )
                }

                if (!running.get()) {
                    startStreaming()
                }
            }

            ACTION_STOP -> {
                stopStreaming()
                stopSelf()
            }

            ACTION_TOGGLE_MUTE -> {
                muted = !muted
                updateState { it.copy(isMuted = muted, levelPercent = if (muted) 0 else it.levelPercent) }
                refreshNotification()
            }

            ACTION_UPDATE_CONFIG -> {
                val gainDb = intent.getFloatExtra(EXTRA_GAIN_DB, currentState.gainDb)
                val sourceName = intent.getStringExtra(EXTRA_SOURCE)
                gainMultiplier = 10.0.pow(gainDb / 20.0).toFloat()

                val newSource = sourceName?.let { runCatching { MicSource.valueOf(it) }.getOrNull() }
                val sourceChanged = newSource != null && newSource != currentSource
                if (newSource != null) currentSource = newSource

                updateState { it.copy(gainDb = gainDb, source = currentSource) }
                if (sourceChanged && running.get()) {
                    restartRequested = true
                    destroySinkProcess()
                }
            }
        }
        return START_STICKY
    }

    private fun startStreaming() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            updateState { it.copy(isRunning = false, isStarting = false, errorText = "Нет разрешения на микрофон") }
            stopSelf()
            return
        }

        val notif = buildNotification("Подключение USB-микрофона...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        acquireWakeLock()
        running.set(true)
        updateState {
            it.copy(isRunning = false, isStarting = true, statusText = "Активация USB Audio 2.0...", errorText = null)
        }

        workerThread = Thread({
            runAudioLoop()
        }, "UsbMicWorker").also { it.start() }
    }

    private fun runAudioLoop() {
        val sinkBin = File(applicationInfo.nativeLibraryDir, "libuac2_sink.so")
        if (!sinkBin.exists()) {
            failAndStop("Бинарник libuac2_sink.so не найден в ${applicationInfo.nativeLibraryDir}")
            return
        }

        while (running.get()) {
            restartRequested = false
            var audioRecord: AudioRecord? = null
            try {
                updateState { it.copy(statusText = "Настройка USB-гаджета (UAC2)...") }
                val card = UsbGadgetManager.enableUac2(keepAdb)

                updateState {
                    it.copy(
                        isRunning = true,
                        isStarting = false,
                        cardIndex = card,
                        statusText = "Активен • USB Audio 2.0 (48 кГц, карта #$card)",
                        errorText = null
                    )
                }
                refreshNotification()

                val minBufBytes = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val recordBufBytes = maxOf(minBufBytes, PERIOD_FRAMES * 2 * 4)

                audioRecord = AudioRecord(
                    currentSource.audioSource,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    recordBufBytes
                )
                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    // Fallback to standard MIC if UNPROCESSED is unsupported
                    audioRecord.release()
                    audioRecord = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        recordBufBytes
                    )
                }

                val cmd = "${sinkBin.absolutePath} --card $card --rate $SAMPLE_RATE --channels 2 --period $PERIOD_FRAMES --periods 4"
                val proc = ProcessBuilder("su", "-c", cmd)
                    .redirectErrorStream(false)
                    .start()
                sinkProcess = proc

                // Drain stderr in background so process never blocks
                Thread {
                    runCatching { proc.errorStream.bufferedReader().readText() }
                }.start()

                val sinkOut: OutputStream = proc.outputStream
                val monoBuf = ShortArray(PERIOD_FRAMES)
                val stereoBytes = ByteArray(PERIOD_FRAMES * 4) // 2 channels * 2 bytes

                audioRecord.startRecording()

                var frameCounter = 0
                while (running.get() && !restartRequested) {
                    val readSamples = audioRecord.read(monoBuf, 0, monoBuf.size)
                    if (readSamples <= 0) {
                        if (!running.get()) break
                        continue
                    }

                    val isMutedNow = muted
                    val gain = gainMultiplier
                    var sumSq = 0.0

                    var byteIdx = 0
                    for (i in 0 until readSamples) {
                        val sample: Int = if (isMutedNow) {
                            0
                        } else {
                            val scaled = (monoBuf[i] * gain).toInt()
                            scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        }
                        sumSq += sample.toDouble() * sample.toDouble()

                        val lo = (sample and 0xFF).toByte()
                        val hi = ((sample ushr 8) and 0xFF).toByte()
                        // Left channel
                        stereoBytes[byteIdx++] = lo
                        stereoBytes[byteIdx++] = hi
                        // Right channel
                        stereoBytes[byteIdx++] = lo
                        stereoBytes[byteIdx++] = hi
                    }

                    sinkOut.write(stereoBytes, 0, readSamples * 4)

                    frameCounter++
                    if (frameCounter % 5 == 0) { // ~20 Hz UI level updates
                        val rms = sqrt(sumSq / readSamples)
                        val db = if (rms > 1.0) 20.0 * log10(rms / 32767.0) else -60.0
                        val pct = (((db + 55.0) / 55.0) * 100.0).toInt().coerceIn(0, 100)
                        updateState { it.copy(levelPercent = if (isMutedNow) 0 else pct) }
                    }
                }

                runCatching { sinkOut.flush() }
            } catch (e: Exception) {
                if (running.get() && !restartRequested) {
                    val msg = e.message ?: "Ошибка USB-микрофона"
                    updateState { it.copy(errorText = msg, statusText = "Переподключение...") }
                    Thread.sleep(1000)
                }
            } finally {
                runCatching { audioRecord?.stop() }
                runCatching { audioRecord?.release() }
                destroySinkProcess()
            }

            if (running.get() && restartRequested) {
                Thread.sleep(200)
            }
        }

        // Cleanup USB gadget when stopped
        runCatching { UsbGadgetManager.disableUac2() }
        releaseWakeLock()
        updateState {
            it.copy(
                isRunning = false,
                isStarting = false,
                cardIndex = -1,
                levelPercent = 0,
                statusText = "Выключен"
            )
        }
    }

    private fun failAndStop(error: String) {
        running.set(false)
        releaseWakeLock()
        updateState {
            it.copy(
                isRunning = false,
                isStarting = false,
                cardIndex = -1,
                levelPercent = 0,
                statusText = "Ошибка",
                errorText = error
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun destroySinkProcess() {
        val p = sinkProcess
        sinkProcess = null
        if (p != null) {
            runCatching { p.outputStream.close() }
            runCatching { p.destroy() }
        }
    }

    private fun stopStreaming() {
        running.set(false)
        destroySinkProcess()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        running.set(false)
        destroySinkProcess()
        runCatching { unregisterReceiver(usbReceiver) }
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidUsbMic::StreamLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
        }
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "USB Микрофон",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Работа телефона в качестве USB-микрофона"
        }
        mgr.createNotificationChannel(ch)
    }

    private fun refreshNotification() {
        if (!running.get()) return
        val text = if (muted) "Микрофон заглушён (Mute)" else "USB-микрофон активен (48 кГц)"
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val muteIntent = PendingIntent.getService(
            this, 1, Intent(this, UsbMicService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, UsbMicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_notif)
            .setContentTitle("USB Микрофон")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, if (muted) "Вкл. звук" else "Mute", muteIntent)
            .addAction(0, "Выключить", stopIntent)
            .build()
    }
}
