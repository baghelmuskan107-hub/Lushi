package com.lushi.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

class GeminiLiveClient(
    apiKey: String,
    private val model: String,
    private val voice: String,
    private val systemInstruction: String,
    private val listener: Listener
) : WebSocketClient.Listener {

    interface Listener {
        fun onSetupComplete()
        fun onAudio(base64: String)
        fun onUserTranscript(text: String)
        fun onInterimUserTranscript(text: String)
        fun onModelTranscript(text: String)
        fun onInterrupted()
        fun onTurnComplete()
        fun onError(reason: String)
        fun onClosed(reason: String)
    }

    private val ws = WebSocketClient(
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
        this,
        mapOf("x-goog-api-key" to apiKey)
    )

    @Volatile
    private var setupCompleted = false

    @Volatile
    private var setupFailed = false

    private val setupTimeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val setupTimeout = Runnable {
        if (!setupCompleted && !setupFailed) {
            failSetup("Gemini setup timed out: no setupComplete response within 20 seconds")
            ws.disconnect()
        }
    }

    fun connect() {
        setupTimeoutHandler.postDelayed(setupTimeout, 20_000L)
        ws.connect()
    }

    @Synchronized
    private fun failSetup(reason: String) {
        if (setupCompleted || setupFailed) return
        setupFailed = true
        setupTimeoutHandler.removeCallbacks(setupTimeout)
        listener.onError(reason)
    }

    fun disconnect() {
        setupTimeoutHandler.removeCallbacks(setupTimeout)
        ws.disconnect()
    }

    fun sendAudio(pcm16: ByteArray) {
        val blob = JSONObject()
            .put("data", Base64.encodeToString(pcm16, Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=16000")
        ws.sendText(JSONObject().put("realtimeInput", JSONObject().put("audio", blob)).toString())
    }

    fun sendAudioStreamEnd() {
        ws.sendText(
            JSONObject()
                .put("realtimeInput", JSONObject().put("audioStreamEnd", true))
                .toString()
        )
    }

    override fun onOpen() {
        try {
            ws.sendText(buildSetup().toString())
        } catch (t: Throwable) {
            failSetup(t.message ?: "Failed to start the session")
        }
    }

    override fun onMessage(text: String) {
        try {
            handleServerMessage(JSONObject(text))
        } catch (t: Throwable) {
            failSetup("Invalid Gemini response: ${t.message ?: "Unable to parse server response"}")
        }
    }

    override fun onClosed(reason: String) {
        setupTimeoutHandler.removeCallbacks(setupTimeout)
        if (!setupCompleted && !setupFailed) setupFailed = true
        listener.onClosed(reason)
    }

    override fun onError(reason: String) {
        if (!setupCompleted) failSetup(reason)
        else listener.onError(reason)
    }

    private fun handleServerMessage(message: JSONObject) {
        val serverError = message.optJSONObject("error")
        if (serverError != null) {
            val code = serverError.optInt("code", 0)
            val status = serverError.optString("status").trim()
            val detail = serverError.optString("message").trim()
            val reason = buildList {
                if (code > 0) add("HTTP $code")
                if (status.isNotEmpty()) add(status)
                if (detail.isNotEmpty()) add(detail)
            }.joinToString(": ").ifBlank { "Gemini rejected the connection request" }
            if (!setupCompleted) failSetup(reason)
            else listener.onError(reason)
            return
        }

        if (message.has("setupComplete")) {
            if (!setupCompleted && !setupFailed) {
                setupCompleted = true
                setupTimeoutHandler.removeCallbacks(setupTimeout)
                listener.onSetupComplete()
            }
            return
        }

        val content = message.optJSONObject("serverContent")
        if (content != null) {
            val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val data = inline.optString("data")
                    val mime = inline.optString("mimeType")
                    if (data.isNotEmpty() && (mime.isEmpty() || mime.contains("audio", ignoreCase = true))) {
                        listener.onAudio(data)
                    }
                }
            }

            transcription(content, "inputTranscription")?.let(listener::onUserTranscript)
            transcription(content, "interimInputTranscription")?.let(listener::onInterimUserTranscript)
            transcription(content, "outputTranscription")?.let(listener::onModelTranscript)

            if (content.optBoolean("interrupted", false)) listener.onInterrupted()
            if (content.optBoolean("turnComplete", false)) listener.onTurnComplete()
        }

        transcriptionOf(message, "inputTranscription")?.let(listener::onUserTranscript)
        transcriptionOf(message, "outputTranscription")?.let(listener::onModelTranscript)
    }

    private fun transcription(parent: JSONObject, key: String): String? {
        return transcriptionOf(parent, key)
    }

    private fun transcriptionOf(parent: JSONObject, key: String): String? {
        val text = parent.optJSONObject(key)?.optString("text").orEmpty()
        return text.takeIf { it.isNotEmpty() }
    }

    private fun buildSetup(): JSONObject {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("temperature", 1.0)
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voice)
                    )
                )
            )

        val vad = JSONObject()
            .put("disabled", false)
            .put("silenceDurationMs", 700)
            .put("prefixPaddingMs", 300)

        val realtimeInputConfig = JSONObject()
            .put("automaticActivityDetection", vad)
            .put("activityHandling", "ACTIVITY_HANDLING_UNSPECIFIED")
            .put("turnCoverage", "TURN_INCLUDES_ONLY_ACTIVITY")

        val cleanModel = model.trim().removePrefix("models/")
        val setup = JSONObject()
            .put("model", "models/$cleanModel")
            .put("generationConfig", generationConfig)
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemInstruction))
                )
            )
            .put("realtimeInputConfig", realtimeInputConfig)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())

        return JSONObject().put("setup", setup)
    }
}
