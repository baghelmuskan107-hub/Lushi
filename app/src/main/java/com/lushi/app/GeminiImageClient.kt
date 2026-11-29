package com.lushi.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

object GeminiImageClient {

    fun generate(
        apiKey: String,
        model: String,
        prompt: String,
        aspectRatio: String = "1:1"
    ): Bitmap {
        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put(
                        "responseModalities",
                        JSONArray().put("TEXT").put("IMAGE")
                    )
                    .put(
                        "imageConfig",
                        JSONObject()
                            .put("aspectRatio", aspectRatio)
                            .put("imageSize", "1K")
                    )
            )

        val url = URL(
            "https://generativelanguage.googleapis.com/v1beta/models/" +
                Uri.encode(model) + ":generateContent"
        )
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                BufferedReader(InputStreamReader(input)).readText()
            }.orEmpty()
            if (code !in 200..299) {
                val message = try {
                    JSONObject(text).optJSONObject("error")?.optString("message")
                } catch (_: Throwable) {
                    null
                }
                throw IllegalStateException(
                    message?.takeIf { it.isNotBlank() } ?: "Image API error ($code)"
                )
            }
            val parts = try {
                JSONObject(text)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
            } catch (_: Throwable) {
                null
            } ?: throw IllegalStateException("Image response samajh nahi aaya")
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inline = part.optJSONObject("inlineData")
                    ?: part.optJSONObject("inline_data")
                    ?: continue
                val data = inline.optString("data")
                if (data.isBlank()) continue
                val bytes = Base64.decode(data, Base64.DEFAULT)
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw IllegalStateException("Image decode nahi hui")
            }
            throw IllegalStateException("Model ne image nahi di — prompt badal ke dekho")
        } finally {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}
