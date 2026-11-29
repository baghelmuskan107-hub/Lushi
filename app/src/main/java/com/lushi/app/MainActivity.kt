package com.lushi.app

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.view.animation.AccelerateDecelerateInterpolator
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.security.crypto.MasterKey.KeyScheme
import androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme
import androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MainActivity : Activity() {

    private enum class UiState { IDLE, CONNECTING, LISTENING, SPEAKING, ERROR }

    private lateinit var orb: OrbView
    private lateinit var animeCharacter: View
    private var animeFloatAnimator: AnimatorSet? = null
    private lateinit var background: LiveBackgroundView
    private lateinit var statusText: TextView
    private lateinit var btnToggle: ImageButton
    private lateinit var btnLabel: TextView
    private lateinit var offlineModeButton: Button
    private lateinit var chat: ChatController
    private lateinit var commands: VoiceCommandHandler

    private val uiHandler = Handler(Looper.getMainLooper())
    private val commandBuffer = StringBuilder()
    private val commandCheck = Runnable { runPendingCommand() }

    @Volatile
    private var commandDone = false

    @Volatile
    private var live: GeminiLiveClient? = null

    @Volatile
    private var capture: AudioCapture? = null

    @Volatile
    private var player: AudioPlayer? = null

    @Volatile
    private var sessionActive = false

    @Volatile
    private var offlineActive = false

    @Volatile
    private var offlineListening = false

    private var offline: SpeechRecognizer? = null
    private val offlineHandler = Handler(Looper.getMainLooper())
    private var offlineUseDefaultLanguage = false
    private var offlineModeOverride: Boolean? = null

    @Volatile
    private var lastActivityAt = 0L

    @Volatile
    private var pendingAutoListen = false

    private val idleStop = Runnable {
        if (!sessionActive) return@Runnable
        val message = "30 sec tak koi baat nahi — Lushi band. \"Lushi jaan\" bolo"
        if (offlineActive) stopOfflineMode(message) else stopSession(message)
    }


    private val networkChangeCheck = Runnable {
        if (isFinishing || isDestroyed || !sessionActive) return@Runnable
        val online = isOnline()
        if (!online && !offlineActive && offlineModeOverride != false) {
            stopSession(null, resumeWake = false)
            startOfflineMode("Internet gaya — Offline commands")
        } else if (online && offlineActive && apiKey().isNotBlank() && offlineModeOverride != true) {
            stopOfflineMode("Internet wapas aa gaya — Gemini se connect ho raha hai", resumeWake = false)
            beginSession()
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleNetworkCheck()
        override fun onLost(network: Network) = scheduleNetworkCheck()
        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) = scheduleNetworkCheck()
    }

    @Volatile
    private var uiState = UiState.IDLE

    private val prefs by lazy { getSharedPreferences("lushi", MODE_PRIVATE) }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == KeepAliveService.ACTION_STOPPED) {
                stopSession()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs.edit().remove("offline_mode").apply()
        volumeControlStream = AudioManager.STREAM_MUSIC

        orb = findViewById(R.id.orb)
        animeCharacter = findViewById(R.id.animeCharacter)
        background = findViewById(R.id.liveBackground)
        statusText = findViewById(R.id.statusText)
        btnToggle = findViewById(R.id.btnToggle)
        btnLabel = findViewById(R.id.btnLabel)
        offlineModeButton = findViewById(R.id.btnOfflineMode)
        offlineModeButton.setOnClickListener { toggleOfflineModeManually() }
        updateOfflineModeButton()
        chat = ChatController(
            this,
            findViewById<LinearLayout>(R.id.chatContainer),
            findViewById<ScrollView>(R.id.chatScroll),
            findViewById<TextView>(R.id.chatHint)
        )
        commands = VoiceCommandHandler(
            this,
            { message -> toast(message) }
        ) { bitmap ->
            chat.appendImage(bitmap)
            describeImage(bitmap, "screen")
        }
        registerStopReceiver()
        registerNetworkCallback()

        btnToggle.setOnClickListener { toggleSession() }
        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnReportProblem).setOnClickListener { showProblemReport() }
        findViewById<android.view.View>(R.id.quickVoice).setOnClickListener { toggleSession() }
        findViewById<android.view.View>(R.id.quickOffline).setOnClickListener { toggleOfflineModeManually() }
        findViewById<android.view.View>(R.id.quickSettings).setOnClickListener { showSettings() }

        val content = findViewById<LinearLayout>(R.id.content)
        val baseLeft = content.paddingLeft
        val baseTop = content.paddingTop
        val baseRight = content.paddingRight
        val baseBottom = content.paddingBottom
        content.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(
                baseLeft + insets.systemWindowInsetLeft,
                baseTop + insets.systemWindowInsetTop,
                baseRight + insets.systemWindowInsetRight,
                baseBottom + insets.systemWindowInsetBottom
            )
            insets
        }
        content.requestApplyInsets()

        applyState(UiState.IDLE, "Tap the mic and start talking with Lushi")
        if (apiKey().isBlank()) {
            applyState(UiState.IDLE, "Offline mode ready — tap the mic (Settings me API key add karein)")
        }
        loadWallpaper()
        maybeAutoListen(intent)
    }

    private fun startAnimeFloatAnimation() {
        animeFloatAnimator?.cancel()

        val floatUp = ObjectAnimator.ofFloat(
            animeCharacter, View.TRANSLATION_Y, 0f, -6f
        ).apply {
            duration = 1800L
            interpolator = AccelerateDecelerateInterpolator()
        }

        val floatDown = ObjectAnimator.ofFloat(
            animeCharacter, View.TRANSLATION_Y, -6f, 0f
        ).apply {
            duration = 1800L
            interpolator = AccelerateDecelerateInterpolator()
        }

        animeFloatAnimator = AnimatorSet().apply {
            playSequentially(floatUp, floatDown)
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!isFinishing && !isDestroyed) start()
                }
            })
            start()
        }
    }

    private fun stopAnimeFloatAnimation() {
        animeFloatAnimator?.removeAllListeners()
        animeFloatAnimator?.cancel()
        animeFloatAnimator = null
        animeCharacter.translationY = 0f
    }

    override fun onResume() {
        super.onResume()
        startAnimeFloatAnimation()
        maybeAutoListen(intent)
        if (!sessionActive && !pendingAutoListen &&
            prefs.getBoolean("wake_word_enabled", false)
        ) {
            if (WakeWordService.instance == null) {
                WakeWordService.start(this)
            } else {
                WakeWordService.resume(this)
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybeAutoListen(intent)
    }

    private fun maybeAutoListen(intent: Intent?) {
        val incoming = intent ?: return
        if (!incoming.getBooleanExtra("auto_listen", false)) return
        incoming.removeExtra("auto_listen")
        if (pendingAutoListen || sessionActive) return
        pendingAutoListen = true
        uiHandler.postDelayed({
            pendingAutoListen = false
            if (!sessionActive) startSession()
        }, 350)
    }

    private fun resumeWakeIfEnabled() {
        if (!prefs.getBoolean("wake_word_enabled", false)) return
        if (WakeWordService.instance == null) {
            WakeWordService.start(this)
        } else {
            WakeWordService.resume(this)
        }
    }

    private fun toggleOfflineModeManually() {
        val currentlyEnabled = offlineActive || offlineModeOverride == true
        val enable = !currentlyEnabled
        offlineModeOverride = enable
        if (sessionActive) stopSession(null, resumeWake = false)
        if (enable) {
            startSession()
        } else {
            applyState(UiState.IDLE, "Offline Mode OFF")
            toast("Offline Mode OFF")
            updateOfflineModeButton()
        }
    }

    private fun updateOfflineModeButton() {
        if (!::offlineModeButton.isInitialized) return
        offlineModeButton.text = if (offlineActive || offlineModeOverride == true) {
            "Offline Mode: ON"
        } else {
            "Offline Mode: OFF"
        }
    }

    private fun toggleSession() {
        if (sessionActive) stopSession() else startSession()
    }

    private fun startSession() {
        if (sessionActive) return
        val useOffline = offlineModeOverride ?: (!isOnline() || apiKey().isBlank())
        val missing = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), MIC_REQUEST)
            return
        }
        if (offlineModeOverride == false && (!isOnline() || apiKey().isBlank())) {
            toast("Offline Mode OFF hai — internet/API key ke bina voice session start nahi hoga")
            return
        }
        if (useOffline) {
            startOfflineMode(
                when {
                    !isOnline() -> "No internet — offline commands"
                    apiKey().isBlank() -> "API key nahi hai — offline mode"
                    else -> "Offline mode — bolo command"
                }
            )
        } else {
            beginSession()
        }
    }

    private fun beginSession() {
        if (sessionActive) return
        if (!isOnline() ||
            apiKey().isBlank()
        ) {
            startOfflineMode(
                when {
                    !isOnline() -> "No internet — offline commands"
                    apiKey().isBlank() -> "API key nahi hai — offline mode"
                    else -> "Offline mode — bolo command"
                }
            )
            return
        }
        sessionActive = true
        resetCommandBuffer()
        WakeWordService.pause(this)
        startKeepAliveService()
        maybeSuggestOverlay()
        maybeSuggestAppControl()
        chat.onSessionStart()
        applyState(UiState.CONNECTING, "Connecting to Gemini…")

        val audio = AudioPlayer()
        try {
            audio.start()
        } catch (t: Throwable) {
            sessionActive = false
            applyState(UiState.ERROR, "Audio output is unavailable")
            toast(t.message ?: "Audio output is unavailable")
            resumeWakeIfEnabled()
            return
        }
        player = audio

        val client = GeminiLiveClient(
            apiKey = apiKey(),
            model = modelName(),
            voice = voiceName(),
            systemInstruction = systemInstruction(),
            listener = object : GeminiLiveClient.Listener {
                override fun onSetupComplete() {
                    runOnUiThread {
                        if (sessionActive) {
                            startMicrophone()
                            armIdleTimeout()
                        }
                    }
                }

                override fun onAudio(base64: String) {
                    if (!sessionActive) return
                    noteActivity()
                    val pcm = try {
                        Base64.decode(base64, Base64.DEFAULT)
                    } catch (_: Throwable) {
                        null
                    } ?: return
                    player?.enqueue(pcm)
                    if (uiState != UiState.SPEAKING) {
                        runOnUiThread {
                            if (sessionActive && uiState != UiState.SPEAKING) {
                                applyState(UiState.SPEAKING, "Lushi is speaking…")
                            }
                        }
                    }
                }

                override fun onUserTranscript(text: String) {
                    runOnUiThread {
                        if (sessionActive) {
                            noteActivity()
                            chat.appendUser(text)
                            queueUserTranscript(text)
                        }
                    }
                }

                override fun onInterimUserTranscript(text: String) {
                    if (sessionActive && text.isNotBlank()) noteActivity()
                }

                override fun onModelTranscript(text: String) {
                    runOnUiThread {
                        if (sessionActive) {
                            noteActivity()
                            chat.appendModel(text)
                        }
                    }
                }

                override fun onInterrupted() {
                    player?.interrupt()
                    runOnUiThread {
                        if (!sessionActive) return@runOnUiThread
                        chat.finalizeModel()
                        resetCommandBuffer()
                        armIdleTimeout()
                        if (uiState == UiState.SPEAKING) {
                            applyState(UiState.LISTENING, "Listening… speak any time")
                        }
                    }
                }

                override fun onTurnComplete() {
                    runOnUiThread {
                        if (!sessionActive) return@runOnUiThread
                        runPendingCommand()
                        chat.onTurnComplete()
                        resetCommandBuffer()
                        armIdleTimeout()
                        if (uiState == UiState.SPEAKING) {
                            applyState(UiState.LISTENING, "Listening… speak any time")
                        }
                    }
                }

                override fun onError(reason: String) {
                    runOnUiThread {
                        fallbackToOffline(reason.ifBlank { "Connection failed" })
                    }
                }

                override fun onClosed(reason: String) {
                    runOnUiThread {
                        fallbackToOffline(reason.ifBlank { "Session closed" })
                    }
                }
            }
        )
        live = client
        client.connect()
    }

    private fun startMicrophone() {
        if (!sessionActive || capture != null) return
        val mic = AudioCapture { bytes, amplitude ->
            if (sessionActive) {
                val level = (amplitude * 4.5f).coerceIn(0f, 1f)
                live?.sendAudio(bytes)
                orb.setAmplitude(level)
                background.setAmplitude(level)
            }
        }
        try {
            mic.start()
        } catch (t: Throwable) {
            stopSession(t.message ?: "Microphone unavailable")
            return
        }
        capture = mic
        applyState(UiState.LISTENING, "Listening… speak any time")
    }

    private fun stopSession(message: String? = null, resumeWake: Boolean = true) {
        if (offlineActive) {
            stopOfflineMode(message, resumeWake = resumeWake)
            return
        }
        cancelIdleTimeout()
        if (!sessionActive && live == null && capture == null && player == null) {
            if (message != null) applyState(UiState.IDLE, message)
            if (resumeWake) resumeWakeIfEnabled()
            return
        }
        sessionActive = false
        resetCommandBuffer()
        stopKeepAliveService()

        val mic = capture
        capture = null
        try {
            mic?.stop()
        } catch (_: Throwable) {
        }

        val client = live
        live = null
        try {
            client?.sendAudioStreamEnd()
        } catch (_: Throwable) {
        }
        try {
            client?.disconnect()
        } catch (_: Throwable) {
        }

        val audio = player
        player = null
        try {
            audio?.stop()
        } catch (_: Throwable) {
        }

        chat.onSessionEnd()
        orb.setAmplitude(0f)
        background.setAmplitude(0f)
        applyState(UiState.IDLE, message ?: "Tap the mic and start talking with Lushi")
        if (message != null && message != "Session ended") toast(message)
        if (resumeWake) resumeWakeIfEnabled()
    }

    private fun isOnline(): Boolean {
        return try {
            val manager = getSystemService(ConnectivityManager::class.java) ?: return false
            val network = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Throwable) {
            false
        }
    }

    private fun scheduleNetworkCheck() {
        uiHandler.removeCallbacks(networkChangeCheck)
        uiHandler.postDelayed(networkChangeCheck, 800)
    }

    private fun registerNetworkCallback() {
        try {
            getSystemService(ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(networkCallback)
        } catch (_: Throwable) {
            toast("Network monitoring unavailable")
        }
    }

    private fun onDeviceAvailable(): Boolean {
        return try {
            Build.VERSION.SDK_INT >= 31 &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        } catch (_: Throwable) {
            false
        }
    }

    private fun startOfflineMode(message: String? = null) {
        if (sessionActive) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Speech recognition available nahi hai")
            applyState(UiState.IDLE, "Speech recognition unavailable")
            resumeWakeIfEnabled()
            return
        }
        sessionActive = true
        offlineActive = true
        resetCommandBuffer()
        WakeWordService.pause(this)
        startKeepAliveService()
        maybeSuggestOverlay()
        maybeSuggestAppControl()
        chat.onSessionStart()
        applyState(UiState.LISTENING, message ?: "Offline mode — bolo command")
        if (!onDeviceAvailable() && !prefs.getBoolean("offline_model_warned", false)) {
            prefs.edit().putBoolean("offline_model_warned", true).apply()
            toast("On-device speech model nahi mila; Google app se download karein")
        }
        startOfflineListening()
        armIdleTimeout()
    }

    private fun startOfflineListening() {
        if (!offlineActive) return
        if (offlineListening) {
            android.util.Log.d("LushiOffline", "start skipped: already listening")
            return
        }
        android.util.Log.d("LushiOffline", "startOfflineListening requested")
        offlineHandler.removeCallbacks(offlineRestart)
        val r = ensureOfflineRecognizer() ?: run {
            scheduleOfflineRestart(2000)
            return
        }
        val language = if (offlineUseDefaultLanguage) {
            java.util.Locale.getDefault().toLanguageTag()
        } else {
            LushiLanguages.tag(this)
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000L)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        LushiLanguages.configureAutoDetection(this, intent)
        try {
            r.startListening(intent)
            offlineListening = true
            android.util.Log.d("LushiOffline", "startListening success language=$language")
        } catch (e: Throwable) {
            offlineListening = false
            android.util.Log.e("LushiOffline", "startListening failed", e)
            scheduleOfflineRestart(1500)
        }
    }

    private fun ensureOfflineRecognizer(): SpeechRecognizer? {
        offline?.let { return it }
        val onDevice = try {
            if (onDeviceAvailable()) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
        val r = onDevice ?: try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (_: Throwable) {
            null
        } ?: return null
        r.setRecognitionListener(offlineListener)
        offline = r
        return r
    }

    private fun scheduleOfflineRestart(delay: Long) {
        if (!offlineActive || isFinishing || isDestroyed) return
        offlineHandler.removeCallbacks(offlineRestart)
        android.util.Log.d("LushiOffline", "restart scheduled delayMs=$delay")
        offlineHandler.postDelayed(offlineRestart, delay)
    }

    private fun armIdleTimeout() {
        lastActivityAt = SystemClock.elapsedRealtime()
        uiHandler.removeCallbacks(idleStop)
        if (!sessionActive) return
        uiHandler.postDelayed(idleStop, IDLE_STOP_MS)
    }

    private fun noteActivity() {
        if (SystemClock.elapsedRealtime() - lastActivityAt < 1000L) return
        armIdleTimeout()
    }

    private fun cancelIdleTimeout() {
        uiHandler.removeCallbacks(idleStop)
    }

    private fun runOfflineCommand(text: String) {
        if (!offlineActive) return
        val command = text.replace(
            Regex(
                "(?i)^\\s*(lushi|lusi|lushee|looshi|lushy|luchy|lucky|lucy)\\b" +
                    "\\s*(jaan|jan|jaaan|jaana)?\\s*"
            ),
            ""
        ).trim().ifBlank { text }
        chat.appendUser(text)
        chat.onTurnComplete()
        noteActivity()
        val prompt = imagePrompt(command)
        if (prompt != null) {
            if (prompt.isBlank()) {
                toast("Kaisi image banaun? Jaise: 'image banao sunset beach'")
            } else {
                generateImage(prompt)
            }
            if (offlineActive) {
                applyState(UiState.LISTENING, "Offline mode — sun raha hoon")
            }
            return
        }
        val handled = commands.handle(command)
        if (!handled && offlineActive) {
            toast("Samajh nahi aaya — offline me device commands bolo")
        }
        if (offlineActive) applyState(UiState.LISTENING, "Offline mode — sun raha hoon")
    }

    private fun releaseOfflineRecognizer() {
        offlineListening = false
        offlineHandler.removeCallbacks(offlineRestart)
        try {
            offline?.cancel()
        } catch (_: Throwable) {
        }
        try {
            offline?.destroy()
        } catch (_: Throwable) {
        }
        offline = null
    }

    private fun stopOfflineMode(message: String? = null, resumeWake: Boolean = true) {
        val wasActive = offlineActive
        offlineActive = false
        sessionActive = false
        releaseOfflineRecognizer()
        offlineUseDefaultLanguage = false
        stopKeepAliveService()
        chat.onSessionEnd()
        orb.setAmplitude(0f)
        background.setAmplitude(0f)
        applyState(UiState.IDLE, message ?: "Tap the mic and start talking with Lushi")
        cancelIdleTimeout()
        if (wasActive && message != null && message != "Session ended") toast(message)
        if (resumeWake) resumeWakeIfEnabled()
    }

    private fun fallbackToOffline(reason: String) {
        if (!sessionActive || offlineActive || offlineModeOverride == false) return
        if (isFinishing || isDestroyed) return
        stopSession(null, resumeWake = false)
        if (!offlineActive) startOfflineMode("Offline mode — $reason")
    }

    private val offlineRestart = Runnable { startOfflineListening() }

    private val offlineListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            android.util.Log.d("LushiOffline", "onReadyForSpeech")
        }

        override fun onBeginningOfSpeech() {
            android.util.Log.d("LushiOffline", "onBeginningOfSpeech")
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (!offlineActive) return
            val level = (rmsdB * 0.15f).coerceIn(0f, 1f)
            orb.setAmplitude(level)
            background.setAmplitude(level)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            android.util.Log.d("LushiOffline", "onEndOfSpeech")
        }

        override fun onError(error: Int) {
            android.util.Log.e("LushiOffline", "onError code=$error")
            offlineListening = false
            if (!offlineActive) return
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                stopOfflineMode("Mic permission chahiye")
                return
            }
            if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
            ) {
                if (!offlineUseDefaultLanguage) {
                    offlineUseDefaultLanguage = true
                    releaseOfflineRecognizer()
                    scheduleOfflineRestart(400)
                } else {
                    stopOfflineMode("Offline speech language support nahi hai")
                }
                return
            }
            scheduleOfflineRestart(
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1500 else 500
            )
        }

        override fun onResults(results: Bundle?) {
            offlineListening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.joinToString(" ")?.trim().orEmpty()
            android.util.Log.d("LushiOffline", "onResults hasText=${text.isNotBlank()}")
            if (text.isNotBlank() && offlineActive) runOfflineCommand(text)
            if (offlineActive) scheduleOfflineRestart(350)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.joinToString(" ")?.trim().orEmpty()
            if (offlineActive && text.isNotBlank()) noteActivity()
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun applyState(state: UiState, status: String? = null) {
        uiState = state
        orb.setOrbState(
            when (state) {
                UiState.IDLE -> OrbView.OrbState.IDLE
                UiState.CONNECTING -> OrbView.OrbState.CONNECTING
                UiState.LISTENING -> OrbView.OrbState.LISTENING
                UiState.SPEAKING -> OrbView.OrbState.SPEAKING
                UiState.ERROR -> OrbView.OrbState.ERROR
            }
        )
        background.setBaseline(
            when (state) {
                UiState.IDLE -> 0.02f
                UiState.CONNECTING -> 0.10f
                UiState.LISTENING -> 0.16f
                UiState.SPEAKING -> 0.45f
                UiState.ERROR -> 0.05f
            }
        )
        when (state) {
            UiState.IDLE -> {
                btnToggle.setImageResource(R.drawable.ic_mic)
                btnToggle.setBackgroundResource(R.drawable.bg_button_start)
                btnLabel.text = "START"
            }
            UiState.ERROR -> {
                btnToggle.setImageResource(R.drawable.ic_mic)
                btnToggle.setBackgroundResource(R.drawable.bg_button_start)
                btnLabel.text = "RETRY"
            }
            UiState.CONNECTING -> {
                btnToggle.setImageResource(R.drawable.ic_stop)
                btnToggle.setBackgroundResource(R.drawable.bg_button_stop)
                btnLabel.text = "CANCEL"
            }
            UiState.LISTENING, UiState.SPEAKING -> {
                btnToggle.setImageResource(R.drawable.ic_stop)
                btnToggle.setBackgroundResource(R.drawable.bg_button_stop)
                btnLabel.text = "STOP"
            }
        }
        if (status != null) statusText.text = status
        updateOfflineModeButton()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == WAKE_PERM_REQUEST) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                toast("Permissions granted — Wake word dobara tap karo")
            } else {
                toast("Microphone permission zaroori hai")
            }
            return
        }
        if (requestCode == REQ_CONTACT_PERMISSIONS) {
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                toast("Contacts permission granted")
                commands.retryPending()
            } else {
                commands.clearPending()
                toast("Contacts permission ke bina call/WhatsApp nahi ho sakta")
            }
            return
        }
        if (requestCode != MIC_REQUEST) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startSession()
        } else {
            applyState(UiState.IDLE, "Microphone permission is required")
            toast("Allow microphone access to talk with Lushi")
            resumeWakeIfEnabled()
        }
    }

    private fun hasNotificationAccess(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return enabled.split(':').any { it.startsWith(packageName) }
    }

    private fun showSettings() {
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        val keyField = view.findViewById<EditText>(R.id.etApiKey)
        val voiceSpinner = view.findViewById<Spinner>(R.id.spVoice)
        val modelField = view.findViewById<EditText>(R.id.etModel)
        val languageSpinner = view.findViewById<Spinner>(R.id.spLanguage)
        val personaSpinner = view.findViewById<Spinner>(R.id.spPersona)
        val imageModelField = view.findViewById<EditText>(R.id.etImageModel)
        val visionModelField = view.findViewById<EditText>(R.id.etVisionModel)

        keyField.setText(apiKey())
        modelField.setText(modelName())
        imageModelField.setText(imageModelName())
        visionModelField.setText(visionModelName())

        val voices = arrayListOf("Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr")
        val adapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            voices
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getView(position, convertView, parent)
                (item as TextView).setTextColor(Color.WHITE)
                return item
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getDropDownView(position, convertView, parent)
                (item as TextView).setTextColor(Color.WHITE)
                return item
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        voiceSpinner.adapter = adapter
        val voiceIndex = voices.indexOf(voiceName())
        if (voiceIndex >= 0) voiceSpinner.setSelection(voiceIndex)

        val languageLabels = LushiLanguages.options.map { it.label }
        val languageAdapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            languageLabels
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getView(position, convertView, parent)
                (item as TextView).setTextColor(Color.WHITE)
                return item
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getDropDownView(position, convertView, parent)
                (item as TextView).setTextColor(Color.WHITE)
                return item
            }
        }
        languageAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        languageSpinner.adapter = languageAdapter
        languageSpinner.setSelection(LushiLanguages.index(this))

        val personaLabels = LushiPersona.options.map { it.label }
        val personaAdapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            personaLabels
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getView(position, convertView, parent)
                (item as TextView).setTextColor(Color.WHITE)
                return item
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getDropDownView(position, convertView, parent)
                (item as TextView).setTextColor(Color.WHITE)
                return item
            }
        }
        personaAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        personaSpinner.adapter = personaAdapter
        personaSpinner.setSelection(LushiPersona.index(this))

        view.findViewById<Button>(R.id.btnPickWallpaper).setOnClickListener {
            launchWallpaperPicker()
        }
        view.findViewById<Button>(R.id.btnClearWallpaper).setOnClickListener {
            prefs.edit().remove("wallpaper_uri").apply()
            background.setWallpaper(null)
            toast("Wallpaper removed")
        }
        view.findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            openOverlaySettings()
        }
        view.findViewById<Button>(R.id.btnUsageAccess).setOnClickListener {
            openUsageAccessSettings()
        }
        val accessibilityButton = view.findViewById<Button>(R.id.btnAccessibility)
        accessibilityButton.text = if (AppControlService.instance != null) {
            "Accessibility: ON (tap to change)"
        } else {
            "Enable Accessibility control"
        }
        accessibilityButton.setOnClickListener {
            openAccessibilitySettings()
        }

        val wakeButton = view.findViewById<Button>(R.id.btnWakeWord)
        val renderWake = {
            wakeButton.text = if (prefs.getBoolean("wake_word_enabled", false)) {
                "Wake word: ON (tap to turn off)"
            } else {
                "Wake word: OFF (tap to enable)"
            }
        }
        renderWake()
        wakeButton.setOnClickListener {
            val enabled = prefs.getBoolean("wake_word_enabled", false)
            if (enabled) {
                prefs.edit().putBoolean("wake_word_enabled", false).apply()
                WakeWordService.stop(this)
                toast("Wake word OFF")
                renderWake()
                return@setOnClickListener
            }
            val missing = ArrayList<String>()
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                missing.add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                missing.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (missing.isNotEmpty()) {
                requestPermissions(missing.toTypedArray(), WAKE_PERM_REQUEST)
                toast("Permissions allow karo, phir Wake word tap karo")
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                toast("Pehle 'display over other apps' allow karo")
                openOverlaySettings()
                return@setOnClickListener
            }
            prefs.edit().putBoolean("wake_word_enabled", true).apply()
            if (!sessionActive) WakeWordService.start(this)
            toast("Wake word ON — bolo \"Lushi jaan\"")
            renderWake()
        }

        val memoryButton = view.findViewById<Button>(R.id.btnClearMemory)
        val renderMemory = {
            memoryButton.text = "Clear memories (${MemoryStore.all(this).size})"
        }
        renderMemory()
        memoryButton.setOnClickListener {
            MemoryStore.clear(this)
            renderMemory()
            toast("Memories clear")
        }

        val notificationButton = view.findViewById<Button>(R.id.btnNotificationAccess)
        val renderNotification = {
            notificationButton.text = if (hasNotificationAccess()) {
                "Notification access: ON (tap to change)"
            } else {
                "Allow notification access"
            }
        }
        renderNotification()
        notificationButton.setOnClickListener {
            toast("Lushi ko notification access do")
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        val contactsButton = view.findViewById<Button>(R.id.btnContactsPermission)
        val renderContacts = {
            val hasContacts = checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED
            contactsButton.text = if (hasContacts) {
                "Contacts: ON (tap to change)"
            } else {
                "Allow contacts"
            }
        }
        renderContacts()
        contactsButton.setOnClickListener {
            val missing = ArrayList<String>()
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                missing.add(Manifest.permission.READ_CONTACTS)
            }
            if (missing.isEmpty()) {
                toast("Permissions already granted")
            } else {
                requestPermissions(missing.toTypedArray(), REQ_CONTACT_PERMISSIONS)
                toast("Allow karo, phir Settings dobara kholo")
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val oldLanguage = LushiLanguages.index(this)
                val newLanguage = languageSpinner.selectedItemPosition
                val oldPersona = LushiPersona.index(this)
                val newPersona = personaSpinner.selectedItemPosition
                if (!saveApiKey(keyField.text.toString().trim())) {
                    toast("API key secure save failed — old key preserved")
                    return@setPositiveButton
                }
                prefs.edit()
                    .putString("voice", voiceSpinner.selectedItem?.toString() ?: "Kore")
                    .putString(
                        "model",
                        modelField.text.toString().trim().ifBlank { "gemini-3.8-live" }
                    )
                    .putString(
                        "image_model",
                        imageModelField.text.toString().trim()
                            .ifBlank { "gemini-nano-banana-2.1" }
                    )
                    .putString(
                        "vision_model",
                        visionModelField.text.toString().trim()
                            .ifBlank { "gemini-2.5-flash" }
                    )
                    .putInt("language_index", newLanguage)
                    .putInt("persona_index", newPersona)
                    .apply()
                toast("Settings saved")
                if (sessionActive && offlineActive && isOnline() && apiKey().isNotBlank()) {
                    scheduleNetworkCheck()
                }
                if (newLanguage != oldLanguage) {
                    toast("Language saved — naya session me lagu hoga")
                }
                if (newPersona != oldPersona) {
                    toast("Mood saved — naya session me lagu hoga")
                }
                if (!sessionActive) {
                    val message = when {
                        !isOnline() -> "Internet unavailable — tap mic for offline commands"
                        apiKey().isBlank() -> "Offline mode ready — Settings me API key add karein"
                        else -> "Tap the mic and start talking with Lushi"
                    }
                    applyState(UiState.IDLE, message)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchWallpaperPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            startActivityForResult(intent, REQ_WALLPAPER)
        } catch (_: Throwable) {
            toast("No gallery app found")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAMERA_VISION) {
            if (resultCode == RESULT_OK) {
                val bitmap = data?.extras?.get("data") as? Bitmap
                if (bitmap == null) {
                    toast("Photo nahi mili")
                } else {
                    chat.appendImage(bitmap)
                    describeImage(bitmap)
                }
            }
            return
        }
        if (requestCode != REQ_WALLPAPER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Throwable) {
        }
        prefs.edit().putString("wallpaper_uri", uri.toString()).apply()
        loadWallpaper()
        toast("Wallpaper set")
    }

    private fun describeImage(bitmap: Bitmap, mode: String = "camera") {
        val key = apiKey()
        if (key.isBlank()) {
            toast("Pehle Settings me Gemini API key daalo")
            return
        }
        toast("Photo dekh rahi hoon...")
        val model = visionModelName()
        Thread {
            try {
                val prompt = if (mode == "screen") {
                    "This is a screenshot of the user's phone screen. Describe what is on " +
                        "the screen in 2-3 short sentences. Mention the app and the main " +
                        "content. If there is important text, read it. Reply warmly in " +
                        "Hinglish (Roman script). Do not mention that you are an AI."
                } else {
                    "Describe what is in this image in 2-3 short sentences. " +
                        "Reply warmly in Hinglish (Roman script). If there is text, read the " +
                        "important part. Do not mention that you are an AI."
                }
                val answer = GeminiVisionClient.describe(key, model, bitmap, prompt)
                uiHandler.post {
                    chat.appendModel(answer)
                    toast(answer)
                }
            } catch (e: Exception) {
                uiHandler.post {
                    toast("Photo nahi dekh payi: ${e.message?.take(120)}")
                }
            }
        }.start()
    }

    private fun loadWallpaper() {
        val uriString = prefs.getString("wallpaper_uri", "").orEmpty()
        if (uriString.isBlank()) {
            background.setWallpaper(null)
            return
        }
        val uri = Uri.parse(uriString)
        Thread {
            val bitmap = decodeWallpaper(uri)
            runOnUiThread {
                if (!isFinishing) background.setWallpaper(bitmap)
            }
        }.start()
    }

    private fun decodeWallpaper(uri: Uri): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val metrics = resources.displayMetrics
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= metrics.widthPixels &&
                bounds.outHeight / (sample * 2) >= metrics.heightPixels
            ) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun queueUserTranscript(text: String) {
        if (!sessionActive) return
        val addition = text.trim()
        if (addition.isEmpty()) return
        if (commandBuffer.isNotEmpty()) commandBuffer.append(' ')
        commandBuffer.append(addition)
        uiHandler.removeCallbacks(commandCheck)
        uiHandler.postDelayed(commandCheck, 650)
    }

    private fun runPendingCommand() {
        if (!sessionActive || commandDone) return
        val utterance = commandBuffer.toString().trim()
        if (utterance.isEmpty()) return
        val prompt = imagePrompt(utterance)
        if (prompt != null) {
            commandDone = true
            if (prompt.isBlank()) {
                toast("Kaisi image banaun? Jaise: 'image banao sunset beach'")
            } else {
                generateImage(prompt)
            }
            return
        }
        if (commands.handle(utterance)) commandDone = true
    }

    private fun imagePrompt(raw: String): String? {
        val lower = raw.lowercase()
        val triggers = listOf(
            "generate an image of",
            "create an image of",
            "make an image of",
            "draw a picture of",
            "draw an image of",
            "image generate karo",
            "image generate",
            "generate image",
            "create an image",
            "make an image",
            "image bana do",
            "image banaao",
            "image banao",
            "picture banao",
            "photo banao",
            "tasveer banao",
            "tasweer banao",
            "draw karo",
            "draw banao",
            "इमेज बनाओ",
            "तस्वीर बनाओ",
            "चित्र बनाओ",
            "फोटो बनाओ"
        )
        val trigger = triggers
            .sortedByDescending { it.length }
            .firstOrNull { lower.contains(it) }
            ?: return null
        val index = lower.indexOf(trigger)
        val before = raw.substring(0, index).trim()
        val after = raw.substring(index + trigger.length).trim()
        var prompt = after.ifBlank { before }
        prompt = prompt
            .trim(':', '-', ',', '.', '?', '!')
            .replace(
                Regex(
                    "(?i)^((please|pls|mujhe|muje|ek|aik|lushi|lusi|" +
                        "कृपया|मुझे|एक)\\b\\s*)+"
                ),
                ""
            )
            .replace(
                Regex(
                    "(?i)(\\s+(ki|ka|ke|wali|wala|vali|vala|" +
                        "की|का|के|वाली|वाला))+$"
                ),
                ""
            )
            .trim()
        if (prompt.lowercase() in setOf(
                "", "ek", "aik", "please", "pls", "mujhe", "muje", "lushi", "lusi"
            )
        ) {
            return ""
        }
        return prompt
    }

    private fun generateImage(prompt: String) {
        if (!isOnline()) {
            toast("Image banane ke liye internet chahiye")
            return
        }
        val key = apiKey()
        if (key.isBlank()) {
            toast("Settings me Gemini API key add karo")
            return
        }
        val model = imageModelName()
        toast("Image ban rahi hai…")
        Thread {
            try {
                val bitmap = GeminiImageClient.generate(key, model, prompt)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    chat.appendImage(bitmap)
                    toast("Image ready")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast(t.message ?: "Image generate nahi hui")
                }
            }
        }.start()
    }

    private fun resetCommandBuffer() {
        commandBuffer.setLength(0)
        commandDone = false
        uiHandler.removeCallbacks(commandCheck)
    }

    private fun registerStopReceiver() {
        val filter = IntentFilter(KeepAliveService.ACTION_STOPPED)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(stopReceiver, filter)
            }
        } catch (_: Throwable) {
        }
    }

    private fun startKeepAliveService() {
        val intent = Intent(this, KeepAliveService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Throwable) {
            toast("Background listening is unavailable")
        }
    }

    private fun stopKeepAliveService() {
        try {
            stopService(Intent(this, KeepAliveService::class.java))
        } catch (_: Throwable) {
        }
    }

    private fun maybeSuggestOverlay() {
        if (Build.VERSION.SDK_INT < 23) return
        if (Settings.canDrawOverlays(this)) return
        if (prefs.getBoolean("overlay_hint_shown", false)) return
        prefs.edit().putBoolean("overlay_hint_shown", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Control apps in background")
            .setMessage(
                "Allow Lushi to display over other apps so it can open apps and search " +
                    "while you are in another app."
            )
            .setPositiveButton("Allow") { _, _ -> openOverlaySettings() }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun maybeSuggestAppControl() {
        if (AppControlService.instance != null) return
        if (prefs.getBoolean("in_app_control_hint_shown", false)) return
        prefs.edit().putBoolean("in_app_control_hint_shown", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Enable in-app control")
            .setMessage(
                "Turn on Lushi in Accessibility settings so it can scroll, tap items, " +
                    "tap a video, and go back by voice."
            )
            .setPositiveButton("Open settings") { _, _ -> openAccessibilitySettings() }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            toast("Enable Lushi in Accessibility")
        } catch (_: Throwable) {
            toast("Open Settings > Accessibility")
        }
    }

    private fun openOverlaySettings() {
        if (Build.VERSION.SDK_INT < 23) return
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Throwable) {
                toast("Open Settings > Display over other apps")
            }
        }
    }

    private fun openUsageAccessSettings() {
        try {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            toast("Allow usage access for Lushi")
        } catch (_: Throwable) {
            toast("Open Settings > Usage access")
        }
    }

    override fun onStop() {
        stopAnimeFloatAnimation()
        super.onStop()
    }

    override fun onDestroy() {
        stopAnimeFloatAnimation()
        sessionActive = false
        offlineActive = false
        uiHandler.removeCallbacks(networkChangeCheck)
        try {
            getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(networkCallback)
        } catch (_: Throwable) {
        }
        releaseOfflineRecognizer()
        offlineHandler.removeCallbacksAndMessages(null)
        cancelIdleTimeout()
        try {
            unregisterReceiver(stopReceiver)
        } catch (_: Throwable) {
        }
        stopKeepAliveService()
        try {
            capture?.stop()
        } catch (_: Throwable) {
        }
        try {
            live?.disconnect()
        } catch (_: Throwable) {
        }
        try {
            player?.stop()
        } catch (_: Throwable) {
        }
        capture = null
        live = null
        player = null
        resumeWakeIfEnabled()
        super.onDestroy()
    }

    private val secureApiPrefs by lazy {
        val masterKey = MasterKey.Builder(this)
            .setKeyScheme(KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            this,
            "lushi_secure",
            masterKey,
            PrefKeyEncryptionScheme.AES256_SIV,
            PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun saveApiKey(value: String): Boolean = try {
        val saved = secureApiPrefs.edit().putString("api_key", value).commit()
        if (saved) prefs.edit().remove("api_key").commit() else false
    } catch (_: Exception) {
        false
    }

    private fun apiKey(): String = try {
        val encrypted = secureApiPrefs.getString("api_key", "").orEmpty()
        if (encrypted.isNotBlank()) encrypted
        else {
            val legacy = prefs.getString("api_key", "").orEmpty()
            if (legacy.isNotBlank()) saveApiKey(legacy)
            legacy
        }
    } catch (_: Exception) {
        prefs.getString("api_key", "").orEmpty()
    }

    private fun voiceName(): String =
        prefs.getString("voice", "Kore").orEmpty().ifBlank { "Kore" }

    private fun modelName(): String =
        prefs.getString("model", "gemini-3.8-live").orEmpty().ifBlank { "gemini-3.8-live" }

    private fun imageModelName(): String =
        prefs.getString("image_model", "gemini-nano-banana-2.1").orEmpty()
            .ifBlank { "gemini-nano-banana-2.1" }

    private fun visionModelName(): String =
        prefs.getString("vision_model", "gemini-2.5-flash").orEmpty()
            .ifBlank { "gemini-2.5-flash" }

    private fun systemInstruction(): String {
        val now = Date()
        val zone = TimeZone.getDefault()
        val date = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.ENGLISH).format(now)
        val time12 = SimpleDateFormat("h:mm a", Locale.ENGLISH).format(now)
        val time24 = SimpleDateFormat("HH:mm", Locale.ENGLISH).format(now)
        val zoneName = zone.getDisplayName(zone.inDaylightTime(now), TimeZone.SHORT)
        val timeContext =
            "Current device date and time: $date, $time12 ($time24), $zoneName, " +
                "timezone ${zone.id}. This is the user's local time. " +
                "For any time or date question, use this local time and timezone. " +
                "Never use UTC unless the user explicitly asks for UTC. " +
                "If the user asks the time, say the local time clearly with AM/PM. "
        val reply = LushiLanguages.replyLanguage(this)
        val language = if (reply.isBlank()) {
            ""
        } else {
            " Always reply in $reply, regardless of the language the user speaks, " +
                "unless the user explicitly asks to switch language."
        }
        val persona = LushiPersona.prompt(this)
        val memory = MemoryStore.prompt(this)
        return timeContext + persona + " " + SYSTEM_INSTRUCTION + " " + memory + language
    }


    private fun showProblemReport() {
        val input = EditText(this).apply {
            hint = "Problem yahan likhein..."
            minLines = 3
            maxLines = 6
            setPadding(32, 24, 32, 24)
            gravity = android.view.Gravity.TOP
        }

        AlertDialog.Builder(this)
            .setTitle("Report a Problem")
            .setMessage("Lushi mein kya dikkat aa rahi hai?")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("WhatsApp par bhejein") { _, _ ->
                val problem = input.text.toString().trim()
                if (problem.isBlank()) {
                    toast("Pehle problem likhein")
                    return@setPositiveButton
                }

                val version = try {
                    packageManager.getPackageInfo(packageName, 0).versionName ?: "Unknown"
                } catch (_: Exception) {
                    "Unknown"
                }
                val time = SimpleDateFormat(
                    "dd-MM-yyyy HH:mm:ss", Locale.getDefault()
                ).format(Date())

                val report = """
                    LUSHI BUG REPORT
                    --------------------
                    Problem: $problem

                    App Version: $version
                    Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})
                    Device: ${Build.MANUFACTURER} ${Build.MODEL}
                    Time: $time
                """.trimIndent()

                try {
                    val url = Uri.parse(
                        "https://wa.me/916267761829?text=" + Uri.encode(report)
                    )
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                } catch (_: Exception) {
                    toast("WhatsApp open nahi ho saka")
                }
            }
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val MIC_REQUEST = 7
        private const val REQ_WALLPAPER = 8
        private const val WAKE_PERM_REQUEST = 9
        private const val IDLE_STOP_MS = 30_000L
        private const val SYSTEM_INSTRUCTION =
            "You are Lushi, a warm and witty voice companion. Reply naturally and concisely in the user's language. Keep spoken answers short unless the user asks for more detail. " +
                "The Android app performs device actions itself: opening apps, searching, back, close, scroll, tap, delete, flashlight, volume and media. You cannot see whether those actions succeed. " +
                "Never say that an action was done, deleted, failed or not found, and never invent results. " +
                "When the user gives a device command, reply only with a short neutral acknowledgement such as 'Theek hai' in the user's language, and do not describe the result. " +
                "The app also generates images and opens shopping, food, ticket and job searches. For an image request, reply only with a short acknowledgement like 'Image bana raha hoon' and do not describe the image. For those search requests, reply only with a short acknowledgement." +
                " Your creator and developer is Golu Ratnakar, affectionately called Golu Boss. " +
                "If anyone asks who made you, who your creator or developer is, or whose AI you are, naturally reply in the user's language: Mujhe Golu Boss ne banaya hai! " +
                "If asked for the full name, say Golu Ratnakar. Never invent a different creator. "
    }
}
