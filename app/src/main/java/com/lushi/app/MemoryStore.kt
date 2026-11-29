package com.lushi.app

import android.content.Context
import org.json.JSONArray

object MemoryStore {

    private const val KEY = "memories"
    private const val MAX = 40
    private const val MAX_LENGTH = 500

    fun all(context: Context): List<String> {
        val raw = context.getSharedPreferences("lushi", Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf { it.isNotBlank() }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun add(context: Context, fact: String): Boolean {
        val clean = fact.trim().take(MAX_LENGTH)
        if (clean.isBlank()) return false
        val items = all(context).toMutableList()
        if (items.any { it.equals(clean, ignoreCase = true) }) return false
        items.add(clean)
        while (items.size > MAX) items.removeAt(0)
        save(context, items)
        return true
    }

    fun remove(context: Context, fact: String): Boolean {
        val clean = fact.trim()
        if (clean.isBlank()) return false
        val items = all(context).toMutableList()
        val removed = items.removeAll { it.contains(clean, ignoreCase = true) }
        if (removed) save(context, items)
        return removed
    }

    fun clear(context: Context) {
        context.getSharedPreferences("lushi", Context.MODE_PRIVATE)
            .edit().remove(KEY).apply()
    }

    fun prompt(context: Context): String {
        val items = all(context)
        if (items.isEmpty()) return ""
        return "Things you remember about the user: " + items.joinToString("; ") +
            ". Use them naturally when relevant; do not list them all unless the user asks."
    }

    private fun save(context: Context, items: List<String>) {
        val array = JSONArray()
        items.forEach { array.put(it) }
        context.getSharedPreferences("lushi", Context.MODE_PRIVATE)
            .edit().putString(KEY, array.toString()).apply()
    }
}
