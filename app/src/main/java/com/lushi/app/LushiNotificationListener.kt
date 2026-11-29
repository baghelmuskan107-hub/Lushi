package com.lushi.app

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.ArrayDeque

object NotificationStore {
    data class Item(
        val key: String,
        val pkg: String,
        val title: String,
        val text: String,
        val time: Long
    )

    private const val MAX = 25
    private val items = ArrayDeque<Item>()

    @Synchronized
    fun add(key: String, pkg: String, title: String, text: String) {
        items.removeAll { it.key == key }
        items.addLast(Item(key, pkg, title, text, System.currentTimeMillis()))
        while (items.size > MAX) items.removeFirst()
    }

    @Synchronized
    fun recent(limit: Int = 5): List<Item> =
        items.toList().takeLast(limit).reversed()

    @Synchronized
    fun clear() {
        items.clear()
    }

    @Synchronized
    fun size(): Int = items.size
}

class LushiNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        val flags = notification.flags
        if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (flags and Notification.FLAG_ONGOING_EVENT != 0) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString()?.trim().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        NotificationStore.add(sbn.key ?: "$pkg|$title|$text", pkg, title, text)
    }
}
