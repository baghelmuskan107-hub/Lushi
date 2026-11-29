package com.lushi.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.RecognizerIntent

data class LanguageOption(val label: String, val tag: String, val reply: String)

object LushiLanguages {

    val options = listOf(
        LanguageOption("Auto (user's language)", "en-IN", ""),
        LanguageOption("Hindi", "hi-IN", "Hindi (Devanagari)"),
        LanguageOption("English", "en-IN", "English"),
        LanguageOption("Hinglish", "en-IN", "Hinglish (Roman Hindi mixed with English)"),
        LanguageOption("Urdu", "ur-IN", "Urdu"),
        LanguageOption("Marathi", "mr-IN", "Marathi"),
        LanguageOption("Bengali", "bn-IN", "Bengali"),
        LanguageOption("Tamil", "ta-IN", "Tamil"),
        LanguageOption("Telugu", "te-IN", "Telugu"),
        LanguageOption("Gujarati", "gu-IN", "Gujarati"),
        LanguageOption("Punjabi", "pa-IN", "Punjabi"),
        LanguageOption("Kannada", "kn-IN", "Kannada"),
        LanguageOption("Malayalam", "ml-IN", "Malayalam")
    )

    fun index(context: Context): Int {
        val prefs = context.getSharedPreferences("lushi", Context.MODE_PRIVATE)
        return prefs.getInt("language_index", 0).coerceIn(0, options.size - 1)
    }

    fun option(context: Context): LanguageOption = options[index(context)]

    fun tag(context: Context): String = option(context).tag

    fun replyLanguage(context: Context): String = option(context).reply

    fun configureAutoDetection(context: Context, intent: Intent): Intent {
        if (Build.VERSION.SDK_INT < 34 || index(context) != 0) return intent

        val allowedLanguages = ArrayList(options.map { it.tag }.distinct())
        intent.putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
        intent.putStringArrayListExtra(
            RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
            ArrayList(allowedLanguages)
        )
        intent.putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, true)
        intent.putStringArrayListExtra(
            RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES,
            ArrayList(allowedLanguages)
        )
        return intent
    }
}
