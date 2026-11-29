package com.lushi.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

class WakeWordService : Service(), RecognitionListener {

    companion object {
        @Volatile
        var instance: WakeWordService? = null
            private set

        private const val CHANNEL_ID = "lushi_wake"
        private const val NOTIFICATION_ID = 1102
        private const val ACTION_TURN_OFF = "com.lushi.app.action.WAKE_OFF"

        fun start(context: Context) {
            try {
                val intent = Intent(context, WakeWordService::class.java)
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
            }
        }

        fun pause(context: Context) {
            instance?.pauseRecognition()
        }

        fun resume(context: Context) {
            instance?.resumeRecognition()
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, WakeWordService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var paused = false
    private var destroyed = false
    private var listening = false
    private var micRetries = 0
    private var lastOnline = true
    private var lastLanguage = ""
    private var forceStandardRecognizer = false

    private val restartRunnable = Runnable { startListening() }
    private val timeoutRunnable = Runnable {
        if (listening && !paused && !destroyed) {
            releaseRecognizer()
            scheduleRestart(300)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val notification = buildNotification(false)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TURN_OFF) {
            getSharedPreferences("lushi", MODE_PRIVATE)
                .edit()
                .putBoolean("wake_word_enabled", false)
                .apply()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!getSharedPreferences("lushi", MODE_PRIVATE)
                .getBoolean("wake_word_enabled", false)
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        paused = KeepAliveService.active
        if (paused) {
            updateNotification(true)
            handler.postDelayed({
                if (paused && !KeepAliveService.active && !destroyed) {
                    paused = false
                    updateNotification(false)
                    startListening()
                }
            }, 1500)
        } else {
            startListening()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        if (instance === this) instance = null
        releaseRecognizer()
        super.onDestroy()
    }

    private fun pauseRecognition() {
        if (paused) return
        paused = true
        handler.removeCallbacks(restartRunnable)
        releaseRecognizer()
        updateNotification(true)
    }

    private fun resumeRecognition() {
        if (destroyed) return
        paused = false
        micRetries = 0
        updateNotification(false)
        if (listening) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, 500)
    }

    private fun startListening() {
        if (paused || destroyed) return
        if (KeepAliveService.active) {
            if (micRetries < 5) {
                micRetries++
                handler.removeCallbacks(restartRunnable)
                handler.postDelayed(restartRunnable, 800)
            }
            return
        }
        if (listening) return
        micRetries = 0
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            stopSelf()
            return
        }
        val online = isOnline()
        if (recognizer != null && online != lastOnline) {
            releaseRecognizer()
        }
        lastOnline = online
        val language = LushiLanguages.tag(this)
        if (recognizer != null && language != lastLanguage) {
            releaseRecognizer()
        }
        lastLanguage = language
        val r = recognizer ?: try {
            createRecognizer().also {
                it.setRecognitionListener(this)
                recognizer = it
            }
        } catch (_: Throwable) {
            scheduleRestart(2000)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, !online)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        LushiLanguages.configureAutoDetection(this, intent)
        try {
            r.startListening(intent)
            listening = true
            handler.removeCallbacks(timeoutRunnable)
            handler.postDelayed(timeoutRunnable, 15000)
        } catch (_: Throwable) {
            listening = false
            scheduleRestart(1500)
        }
    }

    private fun releaseRecognizer() {
        listening = false
        handler.removeCallbacks(restartRunnable)
        handler.removeCallbacks(timeoutRunnable)
        try {
            recognizer?.cancel()
        } catch (_: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        recognizer = null
    }

    private fun createRecognizer(): SpeechRecognizer {
        if (!forceStandardRecognizer && Build.VERSION.SDK_INT >= 31 && !lastOnline) {
            try {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                    return SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                }
            } catch (_: Throwable) {
            }
        }
        return SpeechRecognizer.createSpeechRecognizer(this)
    }

    private fun isOnline(): Boolean {
        return try {
            val manager = getSystemService(ConnectivityManager::class.java) ?: return false
            val network = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    private fun scheduleRestart(delay: Long = 600) {
        if (paused || destroyed) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delay)
    }

    private fun onHeard(text: String?, final: Boolean = false) {
        if (text.isNullOrBlank() || paused || destroyed) return
        val norm = text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val hasWakeWord = Regex(
            "(^|\\s)(golushi|golusi|golushee|goolushi|go lushi|go lushee|" +
                "गोलुशी|गोलूशी|गोलुसी)(?=\\s|$)"
        ).containsMatchIn(norm)
        if (hasWakeWord) trigger()
    }

    private fun trigger() {
        if (paused || destroyed) return
        paused = true
        handler.removeCallbacks(restartRunnable)
        releaseRecognizer()
        updateNotification(true)
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra("auto_listen", true)
            }
            startActivity(intent)
        } catch (_: Throwable) {
        }
        handler.postDelayed({
            if (paused && !KeepAliveService.active && !destroyed) {
                paused = false
                updateNotification(false)
                startListening()
            }
        }, 12000)
    }

    override fun onReadyForSpeech(params: Bundle?) {}

    override fun onBeginningOfSpeech() {}

    override fun onRmsChanged(rmsdB: Float) {}

    override fun onBufferReceived(buffer: ByteArray?) {}

    override fun onEndOfSpeech() {}

    override fun onError(error: Int) {
        listening = false
        handler.removeCallbacks(timeoutRunnable)
        when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> stopSelf()
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleRestart(1500)
            SpeechRecognizer.ERROR_CLIENT -> scheduleRestart(1000)
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                if (!forceStandardRecognizer) {
                    forceStandardRecognizer = true
                    releaseRecognizer()
                    scheduleRestart(500)
                } else {
                    scheduleRestart(3000)
                }
            }
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                scheduleRestart(if (isOnline()) 1500 else 4000)
            else -> scheduleRestart(500)
        }
    }

    override fun onResults(results: Bundle?) {
        listening = false
        handler.removeCallbacks(timeoutRunnable)
        onHeard(
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.joinToString(" "),
            final = true
        )
        if (!paused) scheduleRestart(400)
    }

    override fun onPartialResults(partialResults: Bundle?) {
        if (listening) {
            handler.removeCallbacks(timeoutRunnable)
            handler.postDelayed(timeoutRunnable, 15000)
        }
        onHeard(
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.joinToString(" ")
        )
    }

    override fun onEvent(eventType: Int, params: Bundle?) {}

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Lushi wake word",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                description = "Say \"Lushi jaan\" to start listening"
            }
            manager?.createNotificationChannel(channel)
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(pausedNow: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val off = PendingIntent.getService(
            this,
            1,
            Intent(this, WakeWordService::class.java).setAction(ACTION_TURN_OFF),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(
                if (pausedNow) "Lushi session active" else "Lushi wake word ON"
            )
            .setContentText(
                if (pausedNow) "Wake word paused during the session"
                else "Say \"Lushi jaan\" to start talking"
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(
                Notification.Action.Builder(
                    R.drawable.ic_stop,
                    "Turn off",
                    off
                ).build()
            )
            .build()
    }

    private fun updateNotification(pausedNow: Boolean) {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, buildNotification(pausedNow))
        } catch (_: Throwable) {
        }
    }
}
