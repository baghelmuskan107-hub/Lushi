package com.lushi.app

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

const val REQ_CONTACT_PERMISSIONS = 12
const val REQ_CAMERA_VISION = 21

class VoiceCommandHandler(
    private val activity: Activity,
    private val onFeedback: (String) -> Unit,
    private val onScreenshot: ((Bitmap) -> Unit)? = null
) {
    private class AppEntry(val label: String, val norm: String, val pkg: String)

    private val pm = activity.packageManager
    private val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cameraManager =
        activity.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private var apps: List<AppEntry>? = null
    private var torchOn = false
    private var torchId: String? = null
    private var lastLaunchedPkg: String? = null
    private var lastLaunchedAt = 0L
    private var deleteToken = 0
    private var pendingDeleteConfirmation = false
    private var pendingDeletePackage: String? = null
    private var pendingCallNumber: String? = null
    private var pendingCallLabel: String? = null
    private var pendingCallPackage: String? = null
    private var callToken = 0
    private var callExecutionPending = false
    private var lastRaw = ""
    private var pendingCommand: String? = null

    fun handle(raw: String): Boolean {
        val original = raw.trim()
        if (original.length < 2) return false
        lastRaw = original
        val text = normalize(original)
        if (text.isBlank()) return false
        val words = text.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        if (callExecutionPending) {
            if (isCancel(words)) return cancelPendingCall()
            onFeedback("Call verification pending hai — cancel bolo")
            return true
        }
        if (pendingCallNumber != null) {
            if (isConfirm(words)) return confirmPendingCall()
            if (isCancel(words)) return cancelPendingCall()
            onFeedback("Call pending hai — confirm bolo ya cancel bolo")
            return true
        }
        if (pendingDeleteConfirmation) {
            if (isExplicitDeleteConfirmation(words)) return confirmPendingDelete()
            if (isCancel(words)) return cancelPendingDelete()
            onFeedback("Delete pending hai — confirm delete bolo, ya cancel bolo")
            return true
        }
        deleteToken++

        if (isTimeQuery(words, text)) return tellTime()
        if (isDateQuery(words, text)) return tellDate()
        if (alarmCommand(text)) return true
        if (cameraCommand(text)) return true
        if (screenCommand(text)) return true
        if (notificationCommand(text)) return true
        if (memoryCommand(text)) return true
        if (whatsappCommand(text)) return true
        if (smsCommand(text)) return true
        if (messageCommand(text)) return true
        if (callCommand(text)) return true
        if (isFlashlight(words)) return setTorch(flashlightWanted(words))
        if (isVolume(words) && changeVolume(words, text)) return true
        if (isClose(words, text)) return closeByVoice(words, text)
        if (isAmbiguousBandCommand(words)) return true
        if (isBack(words)) return goBack()
        if (isRecents(words)) return openRecents()
        if (isScroll(words)) return scrollByVoice(words)
        if (isCancel(words)) return cancelTap()
        if (isConfirm(words)) {
            onFeedback("Koi pending confirmation nahi hai")
            return true
        }
        if (isDelete(words)) return deleteByVoice(text)
        if (isHome(words)) return goHome()
        if (isVideoTap(words)) return tapVideo()
        if (isTap(words)) return tapByVoice(text, words)
        if (isNamedButton(words)) return tapByVoice(text, words)

        val mentionsYoutube = words.contains("youtube") || words.contains("यूट्यूब")
        val wantsSearch = words.any { it in searchWords } || words.any { it in playWords }
        if (mentionsYoutube && words.none { it in closeWords } && !isOpen(words) &&
            (wantsSearch || words.size >= 3)
        ) {
            return youtubeSearch(text)
        }
        if (isPlayQuery(words)) return youtubeSearch(text)
        val mentionsGoogle = words.any { it == "google" || it == "गूगल" }
        if (!mentionsYoutube && !mentionsGoogle && serviceQuery(text)) return true
        if (isMedia(words)) return mediaControl(words)
        if (isSearch(words)) {
            val query = searchQuery(text)
            if (query.isNotBlank() && query !in vagueQueries) {
                val forceWeb = words.any { it == "google" || it == "गूगल" }
                return smartSearch(query, forceWeb)
            }
            if (!isOpen(words)) {
                onFeedback("What should I search for?")
                return true
            }
        }
        if (isVagueAppSwitch(words) &&
            findApp(expandTarget(extractTarget(text))) == null
        ) {
            onFeedback("Which app should I open?")
            return true
        }

        val bareApp = words.size <= 3 && findApp(expandTarget(text)) != null
        if (isOpen(words) || bareApp) return openFrom(text)
        return false
    }

    private fun isOpen(words: List<String>): Boolean = words.any { it in openTriggers }

    private fun isClose(words: List<String>, text: String): Boolean {
        if (words.none { it in closeWords }) return false
        if (words.any { it in mediaNouns }) return false
        val explicitClose = words.any { it in closeObjects } ||
            words.any { it in selfCloseNames }
        if (words.any { it in nonCloseBandTargets } && !explicitClose) return false
        if (words.any { it in strongCloseWords }) return words.size <= 10
        if (words.any { it in weakCloseWords }) {
            if (explicitClose) return true
            val target = text.split(' ')
                .filter { it !in weakCloseWords && it !in fillers && it !in openTriggers }
                .joinToString(" ")
                .trim()
            return target.isNotBlank() &&
                findApp(expandTarget(target)) != null
        }
        if (words.size <= 4) return true
        if (explicitClose) return true
        return findApp(expandTarget(extractTarget(text))) != null
    }

    private fun isVagueAppSwitch(words: List<String>): Boolean {
        val vague = words.any { it in otherAppWords }
        val appish = words.any { it in appWords }
        return vague && appish
    }

    private fun isBack(words: List<String>): Boolean =
        words.any { it in backWords } && words.size <= 4

    private fun isRecents(words: List<String>): Boolean =
        words.any { it in recentsWords } && words.size <= 4

    private fun closeCurrent(): Boolean {
        val service = AppControlService.instance
        val ok = if (service != null) service.goHome() else goHome()
        if (ok) onFeedback("Closed")
        return ok
    }

    private fun closeByVoice(words: List<String>, text: String): Boolean {
        if (words.any { it in selfCloseNames }) return closeCurrent()
        val target = text.split(' ')
            .filter {
                it !in weakCloseWords &&
                    it !in strongCloseWords &&
                    it !in fillers &&
                    it !in openTriggers
            }
            .joinToString(" ")
            .trim()
        if (target.isNotBlank()) {
            val app = findApp(expandTarget(target))
            if (app == null) {
                onFeedback("App nahi mila: $target")
                return true
            }
            val current = AppControlService.instance?.activePackage()
            if (current == app.pkg) return closeCurrent()
            onFeedback("${app.label} abhi open nahi hai")
            return true
        }
        if (words.any { it in closeObjects } ||
            words.any { it in strongCloseWords }
        ) {
            return closeCurrent()
        }
        onFeedback("Kaunsa app band karna hai?")
        return true
    }

    private fun isAmbiguousBandCommand(words: List<String>): Boolean {
        if (words.none { it in weakCloseWords }) return false
        if (words.any { it in mediaNouns }) return false
        if (words.any { it in closeObjects }) return false
        if (words.any { it in selfCloseNames }) return false
        return true
    }

    private fun goBack(): Boolean {
        val service = AppControlService.instance
        if (service == null) {
            val ok = goHome()
            if (ok) onFeedback("Home")
            return ok
        }
        val ok = service.goBack()
        onFeedback(if (ok) "Back" else "Couldn't go back")
        return ok
    }

    private fun openRecents(): Boolean {
        val service = AppControlService.instance
        if (service == null) {
            val ok = goHome()
            if (ok) onFeedback("Home")
            return ok
        }
        val ok = service.openRecents()
        onFeedback(if (ok) "Recent apps" else "Couldn't open recents")
        return ok
    }

    private fun isScroll(words: List<String>): Boolean {
        if (words.any { it in tapWords || it in buttonWords }) return false
        if (words.any { it == "scroll" }) return true
        val direction = words.any { it in scrollDownWords || it in scrollUpWords }
        return direction && words.size in 2..3
    }

    private fun scrollByVoice(words: List<String>): Boolean {
        val service = AppControlService.instance
        if (service == null) {
            onFeedback("Enable accessibility in Lushi settings")
            return false
        }
        val forward = words.none { it in scrollUpWords }
        val ok = service.scroll(forward)
        onFeedback(
            when {
                ok && forward -> "Scrolling down"
                ok -> "Scrolling up"
                else -> "Couldn't scroll"
            }
        )
        return ok
    }

    private fun isVideoTap(words: List<String>): Boolean {
        if (words.any { it == "youtube" || it == "यूट्यूब" }) return false
        val mentionsVideo = words.any { it == "video" || it == "वीडियो" }
        if (!mentionsVideo) return false
        return words.any { it in tapWords } ||
            words.any { it == "play" || it in playWords || it in firstWords } ||
            words.any { it == "chalao" || it == "chala" || it == "chalu" }
    }

    private fun isNamedButton(words: List<String>): Boolean =
        words.size <= 5 && words.any { it in namedButtons }

    private fun tapVideo(): Boolean {
        val service = AppControlService.instance
        if (service == null) {
            onFeedback("Enable accessibility in Lushi settings")
            return false
        }
        val ok = service.tapFirstVideo()
        onFeedback(if (ok) "Tapped video" else "No video on screen")
        return ok
    }

    private fun isTap(words: List<String>): Boolean = words.any { it in tapWords }

    private fun tapByVoice(text: String, words: List<String>): Boolean {
        val service = AppControlService.instance
        if (service == null) {
            onFeedback("Enable accessibility in Lushi settings")
            return false
        }
        val position = tapPosition(words)
        if (position != null) {
            val ok = service.tapAtFraction(position.first, position.second)
            onFeedback(if (ok) "Tapped" else "Couldn't tap")
            return ok
        }
        val target = resolveTapTarget(tapTarget(text))
        val wantsButton = words.any { it in buttonWords }
        val wantsFirstButton = wantsButton && words.any { it in firstWords }
        if (target.isBlank() || wantsFirstButton) {
            if (!wantsButton && !wantsFirstButton) {
                onFeedback("Tap target unclear. Please say what to tap or specify a screen position.")
                return false
            }
            val ok = service.tapFirstClickable()
            onFeedback(if (ok) "Tapped first button" else "No enabled button found")
            return ok
        }
        val ok = service.tapText(target)
        onFeedback(if (ok) "Tapped $target" else "Couldn't find \"$target\"")
        return ok
    }

    private fun tapPosition(words: List<String>): Pair<Float, Float>? {
        if (words.any { it in topWords }) return 0.5f to 0.22f
        if (words.any { it in bottomWords }) return 0.5f to 0.78f
        if (words.any { it in leftWords }) return 0.22f to 0.5f
        if (words.any { it in rightWords }) return 0.78f to 0.5f
        if (words.any { it in centerWords }) return 0.5f to 0.5f
        return null
    }

    private fun isConfirm(words: List<String>): Boolean {
        if (words.isEmpty() || words.size > 4) return false
        if (words.any { it in deleteStrongWords }) return false
        return words.any { it in confirmWords } &&
            words.all { it in confirmWords || it in fillers }
    }

    private fun isCancel(words: List<String>): Boolean {
        if (words.isEmpty() || words.size > 4) return false
        return words.all { it in cancelWords || it in fillers }
    }

    private fun isDelete(words: List<String>): Boolean {
        if (words.any { it in likeContextWords }) return false
        if (words.any { it in deleteStrongWords }) return true
        return words.any { it == "remove" } &&
            words.any { it in deleteObjects }
    }

    private fun cancelTap(): Boolean {
        deleteToken++
        val service = AppControlService.instance
        if (service == null) {
            onFeedback("Enable accessibility in Lushi settings")
            return false
        }
        val ok = deleteTapAny(
            service,
            listOf("cancel", "no", "रद्द करें", "रद्द", "नहीं")
        )
        onFeedback(if (ok) "Cancelled" else "Cancel nahi mila")
        return ok
    }

    private fun isExplicitDeleteConfirmation(words: List<String>): Boolean {
        if (words.isEmpty()) return false
        val explicitConfirmWords = setOf(
            "confirm", "yes", "haan", "han", "ha", "ok", "okay",
            "theek", "thik", "हाँ", "हां", "ठीक", "ओके"
        )
        val negativeWords = cancelWords + setOf(
            "mat", "dont", "never", "मत", "नहीं", "ना"
        )
        if (words.any { it in negativeWords }) return false
        return words.any { it in explicitConfirmWords } &&
            words.any { it in deleteStrongWords }
    }

    private fun confirmPendingDelete(): Boolean {
        val service = AppControlService.instance
        if (service == null) {
            onFeedback("Enable accessibility in Lushi settings")
            return false
        }
        val expectedPackage = pendingDeletePackage
        val sameApp = !expectedPackage.isNullOrBlank() &&
            service.activePackage() == expectedPackage
        val dialogVisible = service.hasVisibleText("cancel") ||
            service.hasVisibleText("रद्द करें")
        val confirmVisible = deleteConfirmLabels.any { service.hasVisibleText(it) }

        if (!sameApp || !dialogVisible || !confirmVisible) {
            pendingDeleteConfirmation = false
            pendingDeletePackage = null
            deleteToken++
            onFeedback("Delete dialog verify nahi hua — action cancel")
            return false
        }

        val ok = deleteTapAny(service, deleteConfirmLabels)
        pendingDeleteConfirmation = false
        pendingDeletePackage = null
        deleteToken++
        onFeedback(if (ok) "Delete confirmation sent" else "Confirm button nahi mila")
        return ok
    }

    private fun cancelPendingDelete(): Boolean {
        val service = AppControlService.instance
        val expectedPackage = pendingDeletePackage
        val sameApp = service != null && !expectedPackage.isNullOrBlank() &&
            service.activePackage() == expectedPackage
        val dialogVisible = service != null && (
            service.hasVisibleText("cancel") || service.hasVisibleText("रद्द करें")
        )
        val ok = if (sameApp && dialogVisible) {
            service?.tapFirstOf(listOf("cancel", "रद्द करें", "रद्द")) == true
        } else {
            false
        }

        pendingDeleteConfirmation = false
        pendingDeletePackage = null
        deleteToken++
        onFeedback(if (ok) "Delete cancelled" else "Pending delete cleared")
        return true
    }

    private fun deleteByVoice(text: String): Boolean {
        val service = AppControlService.instance
        if (service == null) {
            onFeedback("Enable accessibility in Lushi settings")
            return false
        }
        val words = text.split(' ')
        if (words.any { it in massDeleteWords }) {
            onFeedback("Ek item select karo, phir delete bolo")
            return true
        }
        val objectMentioned = words.any { it in deleteObjects }
        val token = deleteToken
        var target = deleteTarget(text)
        if (target.isNotBlank() && isGenericDeleteObject(target)) target = ""
        if (target.isBlank()) {
            onFeedback("Deleting")
            val galleryLike = objectMentioned &&
                isGalleryOrFileApp(service.activePackage())
            deleteFindOption(
                service,
                allowMenu = objectMentioned,
                allowLongPress = galleryLike,
                stage = 0,
                token = token
            )
            return true
        }
        if (!service.longPressText(target)) {
            onFeedback("\"$target\" nahi mila")
            return true
        }
        onFeedback("Deleting $target")
        Handler(Looper.getMainLooper()).postDelayed({
            if (token == deleteToken) {
                deleteFindOption(
                    service,
                    allowMenu = true,
                    allowLongPress = false,
                    stage = 0,
                    token = token
                )
            }
        }, 900)
        return true
    }

    private fun deleteFindOption(
        service: AppControlService,
        allowMenu: Boolean,
        allowLongPress: Boolean,
        stage: Int,
        token: Int
    ) {
        if (token != deleteToken) return
        val before = service.windowCount()
        if (deleteTapAny(service, deleteLabels)) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (token == deleteToken) {
                    val dialogShown = service.windowCount() > before ||
                        service.hasVisibleText("cancel") ||
                        service.hasVisibleText("रद्द करें")
                    if (dialogShown) {
                        deleteConfirm(service, token)
                    } else {
                        onFeedback("Delete tap kiya")
                    }
                }
            }, 850)
            return
        }
        if (stage == 0 && allowLongPress) {
            service.longPressCenter()
            Handler(Looper.getMainLooper()).postDelayed({
                if (token == deleteToken) {
                    deleteFindOption(
                        service,
                        allowMenu = allowMenu,
                        allowLongPress = false,
                        stage = 1,
                        token = token
                    )
                }
            }, 900)
            return
        }
        if (stage <= 1 && allowMenu) {
            val opened = deleteTapAny(service, deleteMenuLabels)
            Handler(Looper.getMainLooper()).postDelayed({
                if (token == deleteToken) {
                    deleteFindOption(
                        service,
                        allowMenu = true,
                        allowLongPress = false,
                        stage = 2,
                        token = token
                    )
                }
            }, if (opened) 900 else 250)
            return
        }
        onFeedback("Delete option nahi mila — item open/select karo")
    }

    private fun isGenericDeleteObject(target: String): Boolean {
        val p = target.lowercase()
        if (p.any { it.isDigit() }) return false
        return deleteObjects.any { p == it || p.contains(it) }
    }

    private fun isGalleryOrFileApp(pkg: String?): Boolean {
        if (pkg == null) return false
        val p = pkg.lowercase()
        return p.contains("gallery") || p.contains("photos") ||
            p.contains("documentsui") || p.contains("file") ||
            p.contains("files") || p.contains("media") ||
            p.contains("gallery3d")
    }

    private fun deleteConfirm(service: AppControlService, token: Int) {
        if (token != deleteToken) return
        pendingDeletePackage = service.activePackage()
        pendingDeleteConfirmation = true
        onFeedback("Delete dialog mila. Confirm delete bolo, ya cancel bolo")
    }

    private fun deleteTapAny(service: AppControlService, labels: List<String>): Boolean =
        service.tapFirstOf(labels)

    private fun deleteTarget(text: String): String {
        val drop = deleteStrongWords + deleteObjects + fillers + setOf(
            "remove", "hata", "hatao", "hatado", "mita", "mitao", "mitado",
            "erase", "bhula", "bhulao", "ko", "karo", "kar", "do", "de",
            "please", "the", "a", "an", "is", "it", "usko", "us", "yeh",
            "haan", "han", "yes", "confirm", "ok", "okay", "बस",
            "gallery", "photos", "files", "downloads", "download", "folder",
            "camera", "whatsapp", "instagram", "telegram", "youtube", "from",
            "se", "me", "mein", "par", "pe", "andar", "inside", "isse"
        )
        return text.split(' ')
            .filter { it.isNotBlank() && it !in drop }
            .joinToString(" ")
            .trim()
    }

    private fun resolveTapTarget(target: String): String {
        if (target.isBlank()) return target
        buttonAliases[target]?.let { return it }
        for ((key, value) in buttonAliases) {
            if (target.contains(key)) return value
        }
        return target
    }

    private fun tapTarget(text: String): String {
        val ignore = tapWords + openTriggers + fillers + buttonWords +
            listOf(
                "par", "pe", "on", "ko", "karo", "kar", "do", "de", "dena",
                "screen", "स्क्रीन", "beech", "middle", "center", "बीच"
            )
        return text.split(' ').filter { it.isNotBlank() && it !in ignore }
            .joinToString(" ").trim()
    }

    private fun isFlashlight(words: List<String>): Boolean =
        words.any { it in flashlightWords }

    private fun flashlightWanted(words: List<String>): Boolean {
        if (words.any { it in offWords }) return false
        if (words.any { it in onWords }) return true
        return !torchOn
    }

    private fun setTorch(enable: Boolean): Boolean {
        val manager = cameraManager
        if (manager == null) {
            onFeedback("Flashlight is not available")
            return false
        }
        return try {
            val id = torchId ?: manager.cameraIdList.firstOrNull { cameraId ->
                manager.getCameraCharacteristics(cameraId)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (id == null) {
                onFeedback("No flashlight on this device")
                return false
            }
            torchId = id
            manager.setTorchMode(id, enable)
            torchOn = enable
            onFeedback(if (enable) "Flashlight on" else "Flashlight off")
            true
        } catch (_: Throwable) {
            onFeedback("Couldn't control the flashlight")
            false
        }
    }

    private fun isVolume(words: List<String>): Boolean = words.any { it in volumeWords }

    private fun changeVolume(words: List<String>, text: String): Boolean {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return false
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val down = words.any { it in downWords }
        val up = words.any { it in upWords }
        val mute = words.any { it in muteWords }
        val number = Regex("\\d+").find(text)?.value?.toIntOrNull()
        val target = when {
            mute -> 0
            number != null -> (max * (number.coerceIn(0, 100) / 100f)).toInt()
            down -> (current - max / 10).coerceAtLeast(0)
            up -> (current + max / 10).coerceAtMost(max)
            else -> return false
        }
        return try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            onFeedback("Volume ${target * 100 / max}%")
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isPlayQuery(words: List<String>): Boolean {
        if (words.firstOrNull() !in playWords) return false
        val rest = words.drop(1).filter { it !in playNoise }
        return rest.isNotEmpty() && words.none { it in mediaOnlyWords }
    }

    private fun isMedia(words: List<String>): Boolean {
        if (words.size > 5) return false
        if (words.any { it in mediaOnlyWords }) return true
        if (words.contains("play")) {
            return words.size == 1 || words.all { it == "play" || it in playNoise }
        }
        return false
    }

    private fun mediaControl(words: List<String>): Boolean {
        val code = when {
            words.any { it in nextWords } -> KeyEvent.KEYCODE_MEDIA_NEXT
            words.any { it in prevWords } -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        return try {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            onFeedback("Media updated")
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isSearch(words: List<String>): Boolean =
        words.any { it in searchWords } && words.size <= 8

    private fun searchQuery(text: String): String {
        val ignore = searchWords + openTriggers + fillers +
            listOf(
                "on", "for", "about", "par", "pe", "ke", "bare", "बारे", "में", "me", "के",
                "likho", "likh", "likhna", "type", "dikhao", "dikha"
            )
        return text.split(' ').filter { it.isNotBlank() && it !in ignore }
            .joinToString(" ").trim()
    }

    private fun googleWeb(query: String): Boolean = openUrl(
        "https://www.google.com/search?q=" + Uri.encode(query),
        "Searching for $query"
    )

    private fun smartSearch(query: String, forceWeb: Boolean): Boolean {
        if (forceWeb) return googleWeb(query)
        val fg = foregroundPackage() ?: ""
        val encoded = Uri.encode(query)
        return when {
            fg in youtubePackages -> openUrlInPackage(
                "https://www.youtube.com/results?search_query=$encoded",
                YOUTUBE_PKG,
                "Searching YouTube for $query"
            )
            fg in youtubeMusicPackages -> openUrlInPackage(
                "https://music.youtube.com/search?q=$encoded",
                YOUTUBE_MUSIC_PKG,
                "Searching YouTube Music for $query"
            )
            fg in playStorePackages -> openUrl(
                "market://search?q=$encoded",
                "Searching Play Store for $query"
            )
            fg in mapPackages -> openUrl(
                "geo:0,0?q=$encoded",
                "Searching Maps for $query"
            )
            fg in browserPackages -> openUrlInPackage(
                "https://www.google.com/search?q=$encoded",
                fg,
                "Searching for $query"
            )
            else -> googleWeb(query)
        }
    }

    fun retryPending() {
        val command = pendingCommand ?: return
        pendingCommand = null
        handle(command)
    }

    fun clearPending() {
        pendingCommand = null
    }

    private fun cameraCommand(text: String): Boolean {
        if (text.contains("gallery") || text.contains("album")) return false
        val hasCamera = text.contains("camera") || text.contains("कैमरा")
        val hasPhoto = text.contains("photo") || text.contains("tasveer") ||
            text.contains("तस्वीर")
        val hasSnap = text.contains("snap")
        val wants = text.contains("dekho") || text.contains("batao") ||
            text.contains("kya") || text.contains("see") || text.contains("what")
        val takes = Regex(
            "(?i)\\b(lo|kheencho|kheench|capture|snap)\\b"
        ).containsMatchIn(text)
        val shouldOpen = (hasCamera && (wants || takes || text.contains("kholo"))) ||
            ((hasPhoto || hasSnap) && takes)
        if (!shouldOpen) return false
        return try {
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            activity.startActivityForResult(intent, REQ_CAMERA_VISION)
            onFeedback("Camera kholo, photo lo — phir bataungi")
            true
        } catch (_: Throwable) {
            onFeedback("Camera app nahi mila")
            false
        }
    }

    private fun screenCommand(text: String): Boolean {
        val hasScreen = text.contains("screen") || text.contains("screenshot") ||
            text.contains("स्क्रीन") || text.contains("display")
        if (!hasScreen) return false
        val wantsLabels = text.contains("label") ||
            text.contains("accessibility") ||
            text.contains("button name")
        if ((!wantsLabels && text.contains("button")) ||
            text.contains("tap") || text.contains("scroll") ||
            text.contains("kholo") || text.contains("open") ||
            text.contains("close") || text.contains("back") ||
            text.contains("home")
        ) {
            return false
        }
        val wants = text.contains("dekho") || text.contains("batao") ||
            text.contains("dikhao") || text.contains("kya") ||
            text.contains("padho") || text.contains("samjho") ||
            text.contains("see") || text.contains("what") ||
            text.contains("read") || text.contains("lo") ||
            text.contains("show") || wantsLabels
        if (!wants) return false
        val service = AppControlService.instance
        if (service == null) {
            onFeedback("Pehle Accessibility on karo — Settings me")
            return true
        }

        if (wantsLabels) {
            val labels = service.visibleLabelsInActiveWindow(30)
            onFeedback(
                if (labels.isEmpty()) "Screen par koi readable label nahi mila"
                else "Screen labels: " + labels.joinToString("; ")
            )
            return true
        }

        if (Build.VERSION.SDK_INT < 30) {
            onFeedback("Screen dekhne ke liye Android 11+ chahiye")
            return true
        }
        onFeedback("Screen dekh rahi hoon...")
        service.captureScreen { bitmap ->
            if (bitmap == null) {
                onFeedback("Screenshot nahi mila")
            } else {
                onScreenshot?.invoke(bitmap)
            }
        }
        return true
    }

    private fun notificationCommand(text: String): Boolean {
        if (!text.contains("notification") && !text.contains("नोटिफिकेशन")) return false
        val wantsRead = text.contains("sunao") || text.contains("read") ||
            text.contains("dikhao") || text.contains("batao") ||
            text.contains("kya") || text.contains("show") ||
            text.contains("bol") || text.contains("padho")
        if (!wantsRead) return false
        if (!hasNotificationAccess()) {
            onFeedback("Notification access off hai — Settings me Lushi on karo")
            return true
        }
        val recent = NotificationStore.recent(3)
        if (recent.isEmpty()) {
            onFeedback("Abhi koi notification nahi")
            return true
        }
        val lines = recent.map { item ->
            val app = appLabel(item.pkg)
            val who = item.title.ifBlank { app }
            val body = item.text.ifBlank { item.title }
            "$app: $who — ${body.take(120)}"
        }
        onFeedback("Recent: " + lines.joinToString(" | "))
        return true
    }

    private fun appLabel(pkg: String): String = try {
        val info = activity.packageManager.getApplicationInfo(pkg, 0)
        activity.packageManager.getApplicationLabel(info).toString()
    } catch (_: Throwable) {
        pkg.substringAfterLast('.')
    }

    private fun hasNotificationAccess(): Boolean {
        val enabled = Settings.Secure.getString(
            activity.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return enabled.split(':').any { it.startsWith(activity.packageName) }
    }

    private fun alarmCommand(text: String): Boolean {
        val isTimer = text.contains("timer") || text.contains("टाइमर")
        if (isTimer) return setTimer(text)
        val isAlarm = text.contains("alarm") || text.contains("अलार्म") ||
            text.contains("reminder") || text.contains("रिमाइंडर")
        if (!isAlarm) return false
        val time = parseClockTime(text)
        if (time == null) {
            onFeedback("Kitne baje? Jaise: 'alarm lagao 7 baje subah'")
            return true
        }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, time.first)
            .putExtra(AlarmClock.EXTRA_MINUTES, time.second)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val label = extractAlarmLabel(text)
        if (label.isNotBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        return try {
            activity.startActivity(intent)
            onFeedback("Alarm set: ${formatClock(time)}")
            true
        } catch (_: Throwable) {
            onFeedback("Alarm app nahi mila")
            false
        }
    }

    private fun parseClockTime(text: String): Pair<Int, Int>? {
        val match = Regex(
            "(?i)\\b(\\d{1,2})(?::(\\d{2}))?\\s*(?:am|pm|baje|bje|बजे)?"
        ).find(text) ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: 0
        if (hour > 23 || minute > 59) return null
        val isPm = text.contains("pm") || text.contains("shaam") ||
            text.contains("sham") || text.contains("raat") ||
            text.contains("dopahar") || text.contains("evening") ||
            text.contains("night") || text.contains("afternoon")
        val isAm = text.contains("am") || text.contains("subah") ||
            text.contains("savere") || text.contains("morning")
        if (hour == 12) {
            hour = if (isAm && !isPm) 0 else 12
        } else if (isPm && hour < 12) {
            hour += 12
        } else if (isAm && hour > 12) {
            hour -= 12
        }
        return hour to minute
    }

    private fun extractAlarmLabel(text: String): String {
        var label = text
        val noise = listOf(
            "alarm", "अलार्म", "reminder", "रिमाइंडर", "lagao", "laga", "set",
            "karo", "kar", "do", "de", "subah", "savere", "morning", "shaam",
            "sham", "evening", "raat", "night", "dopahar", "afternoon", "baje",
            "bje", "बजे", "am", "pm", "ka", "ki", "ke", "for", "at",
            "please", "zara"
        )
        for (word in noise) {
            label = label.replace(Regex("(?i)\\b$word\\b"), " ")
        }
        label = label.replace(Regex("\\b\\d{1,2}(?::\\d{2})?\\b"), " ")
        return label.replace(Regex("\\s+"), " ").trim().trim('.', ',', '?', '!')
    }

    private fun setTimer(text: String): Boolean {
        val seconds = parseDurationSeconds(text)
        if (seconds == null || seconds <= 0) {
            onFeedback("Kitne minute ka timer? Jaise: '10 minute ka timer'")
            return true
        }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            activity.startActivity(intent)
            onFeedback("Timer set: ${formatDuration(seconds)}")
            true
        } catch (_: Throwable) {
            onFeedback("Timer app nahi mila")
            false
        }
    }

    private fun parseDurationSeconds(text: String): Int? {
        val hour = Regex("(?i)(\\d+)\\s*(?:hour|hours|ghanta|ghante|घंटा|घंटे)")
            .find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val minute = Regex("(?i)(\\d+)\\s*(?:minute|minutes|min|mins|मिनट)")
            .find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val second = Regex("(?i)(\\d+)\\s*(?:second|seconds|sec|secs|सेकंड)")
            .find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (hour == 0 && minute == 0 && second == 0) {
            val bare = Regex(
                "(?i)^(?:timer\\s+)?(\\d+)\\s*(?:ka\\s+)?(?:timer)?\\s*$"
            ).find(text)?.groupValues?.get(1)?.toIntOrNull()
            if (bare != null) return bare * 60
            return null
        }
        return hour * 3600 + minute * 60 + second
    }

    private fun formatClock(time: Pair<Int, Int>): String {
        val hour = time.first
        val minute = time.second
        val amPm = if (hour < 12) "AM" else "PM"
        val display = when {
            hour == 0 -> 12
            hour > 12 -> hour - 12
            else -> hour
        }
        return "%d:%02d %s".format(display, minute, amPm)
    }

    private fun formatDuration(seconds: Int): String = when {
        seconds % 3600 == 0 -> "${seconds / 3600} ghante"
        seconds % 60 == 0 -> "${seconds / 60} minute"
        else -> "$seconds second"
    }

    private fun memoryCommand(text: String): Boolean {
        val rememberTriggers = listOf(
            "yaad rakho", "yaad rakhna", "yaad rakh", "remember",
            "note karo", "note kar", "याद रखो", "याद रख"
        )
        val remember = rememberTriggers.firstOrNull { text.contains(it) }
        if (remember != null) {
            var fact = text.substringAfter(remember).trim()
            fact = fact.replace(Regex("(?i)^(ki|that|ke|कि)\\s+"), "").trim()
            if (fact.isBlank()) {
                onFeedback("Kya yaad rakhna hai?")
                return true
            }
            val added = MemoryStore.add(activity, fact)
            onFeedback(if (added) "Yaad rakh liya" else "Ye pehle se yaad hai")
            return true
        }
        if (text.contains("kya yaad hai") || text.contains("tumhe kya yaad") ||
            text.contains("what do you remember") || text.contains("memory batao") ||
            text.contains("क्या याद")
        ) {
            val memories = MemoryStore.all(activity)
            if (memories.isEmpty()) {
                onFeedback("Abhi kuch yaad nahi hai")
            } else {
                onFeedback(memories.take(5).joinToString("; "))
            }
            return true
        }
        val forgetTriggers = listOf(
            "bhool jao", "bhool ja", "forget", "bhool do", "भूल जाओ", "भूल जा"
        )
        val forget = forgetTriggers.firstOrNull { text.contains(it) }
        if (forget != null) {
            var fact = text.substringAfter(forget).trim()
            fact = fact.replace(Regex("(?i)^(ki|that|ke|कि)\\s+"), "").trim()
            if (fact.isBlank()) {
                onFeedback("Kya bhoolna hai?")
                return true
            }
            if (fact.contains("sab") || fact.contains("everything") ||
                fact.contains("all")
            ) {
                MemoryStore.clear(activity)
                onFeedback("Saari memories clear")
                return true
            }
            if (fact.length < 3) {
                onFeedback("Kya bhoolna hai?")
                return true
            }
            val removed = MemoryStore.remove(activity, fact)
            onFeedback(if (removed) "Bhool gaya" else "Ye yaad nahi tha")
            return true
        }
        return false
    }

    private fun whatsappCommand(text: String): Boolean {
        val mentionsWhatsApp = text.contains("whatsapp") ||
            Regex("(?i)\\bwa\\b").containsMatchIn(text)
        if (!mentionsWhatsApp) return false
        val parsed = parseMessageTarget(text, "whatsapp") ?: return false
        val number = resolveNumber(parsed.first) ?: return true
        return openWhatsApp(number, parsed.second)
    }

    private fun smsCommand(text: String): Boolean {
        if (!text.contains("sms") && !text.contains("text message")) return false
        val parsed = parseMessageTarget(text, "sms") ?: return false
        val number = resolveNumber(parsed.first) ?: return true
        return openSms(number, parsed.second)
    }

    private fun messageCommand(text: String): Boolean {
        if (text.contains("whatsapp") || text.contains("sms") ||
            text.contains("text message")
        ) {
            return false
        }
        if (!text.contains("message") && !text.contains("msg")) return false
        if (!text.contains(" ko ")) return false
        val parsed = parseMessageTarget(text, "message") ?: return false
        val number = resolveNumber(parsed.first) ?: return true
        return openWhatsApp(number, parsed.second)
    }

    private fun callCommand(text: String): Boolean {
        if (text.contains("whatsapp") || text.contains("sms") ||
            text.contains("message") || text.contains("msg")
        ) {
            return false
        }
        val hasImperative = Regex(
            "(?i)\\b(karo|kardo|kar\\s+do|lagao|milao|milaao|dial)\\b"
        ).containsMatchIn(text)
        val hasPast = Regex(
            "(?i)\\b(aaya|aya|tha|thi|the|raha|rahi|rahe|hoon|hu)\\b"
        ).containsMatchIn(text)
        if (hasPast && !hasImperative) return false
        val strongTriggers = listOf("call", "dial", "milao", "milaao")
        val hasStrong = strongTriggers.any {
            Regex("(?i)\\b$it\\b").containsMatchIn(text)
        }
        val hasPhone = Regex("(?i)\\bphone\\b").containsMatchIn(text)
        val phoneCall = hasPhone && (
            Regex(
                "(?i)\\bphone\\s+(?:karo|kar|karna|karni|kardo|kar\\s+do|" +
                    "lagao|milao|milaao)\\b"
            )
                .containsMatchIn(text) ||
                Regex("(?i)\\bko\\s+phone\\b").containsMatchIn(text) ||
                Regex(
                    "(?i)^phone\\s+(?!ka\\b|ki\\b|ke\\b|volume\\b|settings\\b|" +
                        "kholo\\b|app\\b|pe\\b|par\\b)(.+)$"
                ).containsMatchIn(text)
            )
        if (!hasStrong && !phoneCall) return false
        var target = text
        for (trigger in strongTriggers + listOf("phone")) {
            target = target.replace(Regex("(?i)\\b$trigger\\b"), " ")
        }
        val removeWords = listOf(
            "ko", "karo", "kar", "kardo", "kar do", "lagao", "laga", "lagana", "lagado",
            "mila", "milao", "milaao", "do", "de", "dena", "please", "zara", "abhi", "pe", "par", "se",
            "ka", "ki", "ke", "mujhe", "muje", "main", "mein", "mai",
            "karna", "karni", "karunga", "karungi", "hai", "hain"
        )
        for (word in removeWords) {
            target = target.replace(Regex("(?i)\\b$word\\b"), " ")
        }
        target = target.replace(Regex("\\s+"), " ").trim()
            .trim('.', ',', '?', '!', ':', ';')
        if (target.isBlank()) {
            if (text.trim() == "phone") return false
            onFeedback("Kisko call karun?")
            return true
        }
        if (target in openTriggers) return false
        val excluded = setOf(
            "history", "log", "logs", "app", "apps", "dialer", "phone",
            "settings", "recents", "recent", "call", "calls"
        )
        if (target.split(' ').any { it in excluded }) return false
        val number = resolveNumber(target) ?: return true
        return placeCall(number, target)
    }

    private fun parseMessageTarget(text: String, kind: String): Pair<String, String>? {
        val kindPattern = when (kind) {
            "whatsapp" -> "(?:whatsapp|wa)"
            "sms" -> "(?:sms|text message)"
            else -> "(?:message|msg)"
        }
        val action = "(?:message\\s+)?(?:bhejo|bhej|bhejna|bhejdo|bhej\\s+do|" +
            "karo|kar|kardo|kar\\s+do|likho|likh|send)"
        val patterns = listOf(
            Regex("(?i)^$kindPattern\\s+(?:pe\\s+|par\\s+)?(.+?)\\s+ko\\s+$action\\s*(.*)$"),
            Regex("(?i)^(.+?)\\s+ko\\s+$kindPattern\\s+(?:pe\\s+|par\\s+)?$action\\s*(.*)$"),
            Regex("(?i)^$kindPattern\\s+(?:karo|kar|bhejo|bhej)\\s+(.+?)\\s+ko\\s+(.*)$"),
            Regex(
                "(?i)^$kindPattern\\s+(?:pe\\s+|par\\s+)?(.+?)\\s+ko\\s+" +
                    "(.+?)\\s+(?:bhejo|bhej|send|karo|kar)\\s*$"
            ),
            Regex(
                "(?i)^(.+?)\\s+ko\\s+$kindPattern\\s+" +
                    "(.+?)\\s+(?:bhejo|bhej|send|karo|kar)\\s*$"
            ),
            Regex("(?i)^$kindPattern\\s+(?:pe\\s+|par\\s+)?(.+?)\\s+(.+)$")
        )
        for (pattern in patterns) {
            val match = pattern.find(text) ?: continue
            val name = match.groupValues[1].trim().trim('.', ',', '?', '!', ':', ';')
            var message = match.groupValues[2].trim()
            message = message.replace(Regex("(?i)^ko\\s+"), "").trim()
            if (message.equals("ko", ignoreCase = true)) message = ""
            if (name.isNotBlank() && name !in openTriggers) return name to message
        }
        return null
    }

    private fun resolveNumber(name: String): String? {
        val clean = name.trim().trim('.', ',', '?', '!', ':', ';')
        if (clean.isBlank()) return null
        val digitCount = clean.count { it.isDigit() }
        val numberLike = clean.all {
            it.isDigit() || it == '+' || it == '-' || it == ' ' ||
                it == '(' || it == ')'
        }
        if (numberLike && digitCount >= 3) {
            return normalizeNumber(clean.filter { it.isDigit() || it == '+' })
        }
        if (activity.checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestContactPermissions()
            return null
        }
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?"
        val args = arrayOf("%$clean%")
        try {
            activity.contentResolver.query(uri, projection, selection, args, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                )
                val numberIndex = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                val exactNumbers = linkedSetOf<String>()
                while (cursor.moveToNext()) {
                    val number = cursor.getString(numberIndex)?.trim().orEmpty()
                    if (number.isBlank()) continue
                    val display = cursor.getString(nameIndex).orEmpty()
                    if (display.trim().equals(clean, ignoreCase = true)) {
                        exactNumbers.add(normalizeNumber(number))
                    }
                }
                when (exactNumbers.size) {
                    1 -> return exactNumbers.first()
                    in 2..Int.MAX_VALUE -> {
                        onFeedback("Is naam ke multiple numbers hain: $clean")
                        return null
                    }
                }
            }
        } catch (_: Throwable) {
        }
        onFeedback("Contact nahi mila: $clean")
        return null
    }

    private fun normalizeNumber(raw: String): String {
        val trimmed = raw.trim()
        val hasPlus = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        if (digits.isBlank()) return raw
        if (!hasPlus && digits.length == 10) return "+91$digits"
        if (!hasPlus && digits.length == 11 && digits.startsWith("0")) {
            return "+91" + digits.drop(1)
        }
        if (!hasPlus && digits.length == 12 && digits.startsWith("91")) {
            return "+$digits"
        }
        return if (hasPlus) "+$digits" else digits
    }

    private fun requestContactPermissions() {
        val missing = ArrayList<String>()
        if (activity.checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.READ_CONTACTS)
        }
        if (missing.isEmpty()) return
        pendingCommand = lastRaw
        activity.requestPermissions(missing.toTypedArray(), REQ_CONTACT_PERMISSIONS)
        onFeedback("Contacts permission allow karo, phir command chalega")
    }

    private fun placeCall(number: String, label: String): Boolean {
        val dial = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
        val resolved = dial.resolveActivity(pm)

        if (resolved == null) {
            onFeedback("Dialer app nahi mila")
            return false
        }

        val activityName = resolved.className.orEmpty()
        if (activityName.contains("ResolverActivity", ignoreCase = true) ||
            activityName.contains("ChooserActivity", ignoreCase = true)
        ) {
            onFeedback("Multiple Dialer apps hain. Pehle default Dialer select karo")
            return false
        }

        val dialerPackage = resolved.packageName
        if (dialerPackage.isBlank()) {
            onFeedback("Dialer verify nahi ho paya")
            return false
        }

        pendingCallNumber = number
        pendingCallLabel = label
        pendingCallPackage = dialerPackage
        onFeedback("$label ka number $number hai. Call karun? Confirm ya cancel bolo")
        return true
    }

    private fun cancelPendingCall(): Boolean {
        callToken++
        callExecutionPending = false
        pendingCallNumber = null
        pendingCallLabel = null
        pendingCallPackage = null
        onFeedback("Call cancel kar diya. Call button nahi dabaya")
        return true
    }

    private fun confirmPendingCall(): Boolean {
        val number = pendingCallNumber ?: return false
        val label = pendingCallLabel.orEmpty()
        val expectedPackage = pendingCallPackage

        pendingCallNumber = null
        pendingCallLabel = null
        pendingCallPackage = null

        if (expectedPackage.isNullOrBlank()) {
            callExecutionPending = false
            onFeedback("Dialer verify nahi ho paya")
            return true
        }

        val dial = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
            .setPackage(expectedPackage)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        return try {
            val resolvedPackage = dial.resolveActivity(pm)?.packageName
            if (resolvedPackage != expectedPackage) {
                callExecutionPending = false
                onFeedback("Wahi Dialer verify nahi hua. Call nahi ki")
                return true
            }

            val token = ++callToken
            callExecutionPending = true
            activity.startActivity(dial)
            onFeedback("Dialer khol raha hoon. Number verify kar raha hoon")

            Handler(Looper.getMainLooper()).postDelayed({
                if (token != callToken) return@postDelayed
                val service = AppControlService.instance
                if (service == null) {
                    callExecutionPending = false
                    onFeedback("Accessibility service nahi mila. Call nahi ki")
                    return@postDelayed
                }

                val tapped = service.tapVerifiedCallButton(
                    expectedPackage,
                    number,
                    listOf("call", "make a call", "voice call", "कॉल", "कॉल करें")
                )
                callExecutionPending = false

                onFeedback(
                    if (tapped) "Verified number par Call button dabaya"
                    else "Dialer, number ya Call button verify nahi hua. Call nahi ki"
                )
            }, 1200L)

            true
        } catch (_: Throwable) {
            callExecutionPending = false
            onFeedback("Dialer nahi khul paya")
            false
        }
    }

    private fun openSms(number: String, message: String): Boolean {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("sms_body", message)
        return try {
            activity.startActivity(intent)
            onFeedback("SMS composer khol raha hoon")
            true
        } catch (_: Throwable) {
            onFeedback("SMS app nahi mila")
            false
        }
    }

    private fun openWhatsApp(number: String, message: String): Boolean {
        val digits = number.filter { it.isDigit() }
        if (digits.isBlank()) {
            onFeedback("Number nahi mila")
            return false
        }
        val url = if (message.isBlank()) {
            "https://wa.me/$digits"
        } else {
            "https://wa.me/$digits?text=" + Uri.encode(message)
        }
        val pkg = when {
            pm.getLaunchIntentForPackage("com.whatsapp") != null -> "com.whatsapp"
            pm.getLaunchIntentForPackage("com.whatsapp.w4b") != null -> "com.whatsapp.w4b"
            else -> null
        }
        return if (pkg != null) {
            openUrlInPackage(url, pkg, "WhatsApp khol raha hoon")
        } else {
            openUrl(url, "WhatsApp khol raha hoon")
        }
    }

    private fun isTimeQuery(words: List<String>, text: String): Boolean {
        if (text.contains("timer") || text.contains("time table") ||
            text.contains("timetable") || text.contains("time travel") ||
            text.contains("time machine") || text.contains("time pass") ||
            text.contains("time bach") || text.contains("time lage") ||
            text.contains("time laga") || text.contains("time left") ||
            text.contains("time remaining")
        ) {
            return false
        }
        val hasBaje = words.any { it == "baje" || it == "बजे" }
        if (hasBaje) {
            return words.any { it in bajeAskWords }
        }
        val phrases = listOf(
            "time kya", "kya time", "time batao", "time bata", "time bataiye",
            "current time", "abhi time", "time abhi", "time now", "now time",
            "what time", "what is the time", "what s the time", "tell me the time",
            "samay kya", "kya samay", "samay batao", "samay bata", "abhi samay",
            "टाइम क्या", "क्या टाइम", "टाइम बताओ", "समय क्या", "क्या समय", "समय बताओ"
        )
        if (phrases.any { text.contains(it) }) return true
        return words.size <= 2 &&
            words.any { it == "time" || it == "samay" || it == "टाइम" || it == "समय" }
    }

    private fun isDateQuery(words: List<String>, text: String): Boolean {
        if (text.contains("date of birth") || text.contains("din bhar") ||
            text.contains("din raat")
        ) {
            return false
        }
        val phrases = listOf(
            "date kya", "kya date", "date batao", "date bata", "date bataiye",
            "current date", "today date", "today s date", "what is the date",
            "what s the date", "aaj kya date", "aaj ki date", "aaj ka date",
            "aaj tarikh", "aaj tareekh", "aaj kaun", "aaj konsa", "aaj kaunsa",
            "kaun sa din", "kaunsa din", "konsa din", "din kya", "kya din",
            "din batao", "tarikh kya", "tareekh kya", "tarikh batao",
            "आज क्या तारीख", "आज की तारीख", "आज कौन", "कौन सा दिन",
            "कौनसा दिन", "तारीख क्या", "तारीख बताओ"
        )
        if (phrases.any { text.contains(it) }) return true
        return words.size <= 2 &&
            words.any {
                it == "date" || it == "din" || it == "tarikh" ||
                    it == "tareekh" || it == "तारीख" || it == "दिन"
            }
    }

    private fun tellTime(): Boolean {
        val now = Date()
        val time = SimpleDateFormat("h:mm a", Locale.ENGLISH).format(now)
        val zone = TimeZone.getDefault()
        val zoneName = zone.getDisplayName(zone.inDaylightTime(now), TimeZone.SHORT)
        onFeedback("Abhi $time ($zoneName) hai")
        return true
    }

    private fun tellDate(): Boolean {
        val date = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.ENGLISH).format(Date())
        onFeedback("Aaj $date hai")
        return true
    }

    private fun serviceQuery(text: String): Boolean {
        val service = ServiceLinks.find(text) ?: return false
        val query = ServiceLinks.query(text, service)
        if (query.isBlank()) return false
        return openUrl(service.searchUrl(query), "Opening ${service.label}")
    }

    private fun youtubeSearch(text: String): Boolean {
        val ignore = youtubeNoise + openTriggers + fillers
        val query = text.split(' ').filter { it !in ignore }.joinToString(" ").trim()
        if (query.isBlank()) return openFrom(text)
        return openUrlInPackage(
            "https://www.youtube.com/results?search_query=" + Uri.encode(query),
            YOUTUBE_PKG,
            "Searching YouTube for $query"
        )
    }

    private fun foregroundPackage(): String? {
        val now = System.currentTimeMillis()
        val usage = activity.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        if (usage != null && hasUsageAccess()) {
            val events = usage.queryEvents(now - 120_000L, now)
            val event = UsageEvents.Event()
            var last: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                @Suppress("DEPRECATION")
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    last = event.packageName
                }
            }
            val home = homePackage()
            if (last != null && last != activity.packageName && last != home) return last
        }
        val fallback = lastLaunchedPkg
        if (fallback != null && now - lastLaunchedAt <= 15 * 60_000L) return fallback
        return null
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = activity.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = try {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                activity.packageName
            )
        } catch (_: Throwable) {
            AppOpsManager.MODE_DEFAULT
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun homePackage(): String? = try {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        @Suppress("DEPRECATION")
        activity.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
    } catch (_: Throwable) {
        null
    }

    private fun openUrlInPackage(url: String, pkg: String, feedback: String): Boolean {
        val full = if (url.contains("://")) url else "https://$url"
        return try {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(full))
                    .setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            lastLaunchedPkg = pkg
            lastLaunchedAt = System.currentTimeMillis()
            onFeedback(feedback)
            true
        } catch (_: Throwable) {
            openUrl(full, feedback)
        }
    }

    private fun isHome(words: List<String>): Boolean {
        val mentionsHome = words.any { it in homeWords }
        if (!mentionsHome) return false
        return words.size <= 2 ||
            words.any { it in goWords } ||
            words.any { it in tapWords } ||
            words.any { it in buttonWords }
    }

    private fun goHome(): Boolean {
        return try {
            activity.startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            onFeedback("Going home")
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun openFrom(text: String): Boolean {
        val target = expandTarget(extractTarget(text))
        if (target.isBlank()) return false
        val compact = target.replace(" ", "")
        if (!target.contains(" ") && looksLikeUrl(compact)) {
            return openUrl(compact, "Opening $compact")
        }
        val app = findApp(target)
        if (app != null) {
            val launch = pm.getLaunchIntentForPackage(app.pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return try {
                    activity.startActivity(launch)
                    lastLaunchedPkg = app.pkg
                    lastLaunchedAt = System.currentTimeMillis()
                    onFeedback("Opening ${app.label}")
                    true
                } catch (_: Throwable) {
                    onFeedback("Couldn't open ${app.label}")
                    false
                }
            }
        }
        if (looksLikeUrl(compact)) return openUrl(compact, "Opening $compact")
        if (target.split(' ').size <= 3) {
            onFeedback("Couldn't find \"$target\"")
        }
        return true
    }

    private fun openUrl(url: String, feedback: String): Boolean {
        val full = if (url.contains("://")) url else "https://$url"
        return try {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(full))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            onFeedback(feedback)
            true
        } catch (_: Throwable) {
            onFeedback("No app can open that link")
            false
        }
    }

    private fun extractTarget(text: String): String {
        val kept = text.split(' ').filter { it !in openTriggers && it !in fillers }
        return kept.joinToString(" ").trim()
    }

    private fun expandTarget(target: String): String {
        var value = target
        for ((native, latin) in nativeAliases) {
            if (value.contains(native)) value = value.replace(native, latin)
        }
        return shortAliases[value] ?: value
    }

    private fun findApp(target: String): AppEntry? {
        if (target.isBlank()) return null
        val list = loadApps()
        if (list.isEmpty()) return null
        val query = expandTarget(target)
        var best: AppEntry? = null
        var bestScore = 0
        for (app in list) {
            val score = score(query, app)
            if (score > bestScore) {
                bestScore = score
                best = app
            }
        }
        return if (bestScore >= 55) best else null
    }

    private fun loadApps(): List<AppEntry> {
        apps?.let { return it }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val infos = pm.queryIntentActivities(intent, 0)
        val entries = ArrayList<AppEntry>(infos.size)
        for (info in infos) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = try {
                info.loadLabel(pm).toString()
            } catch (_: Throwable) {
                continue
            }
            if (label.isBlank()) continue
            entries.add(AppEntry(label, normalize(label), pkg))
        }
        val unique = entries.distinctBy { it.pkg + "|" + it.norm }
        apps = unique
        return unique
    }

    private fun score(query: String, app: AppEntry): Int {
        val q = query.trim()
        val n = app.norm
        if (q.isEmpty() || n.isEmpty()) return 0
        if (q == n) return 100
        if (n.startsWith(q) && q.length >= 3) return 85
        if (q.startsWith(n) && n.length >= 3) return 80
        if (n.contains(q) && q.length >= 3) return 70
        if (q.contains(n) && n.length >= 3) return 62
        val qTokens = q.split(' ').filter { it.length >= 2 }
        val nTokens = n.split(' ').filter { it.length >= 2 }
        if (qTokens.isNotEmpty() && qTokens.all { qt -> nTokens.any { it == qt || it.startsWith(qt) } }) {
            return 66
        }
        val distance = levenshtein(q, n)
        val ratio = 1f - distance.toFloat() / maxOf(q.length, n.length)
        if (ratio >= 0.8f) return 56
        if (app.pkg.contains(q.replace(" ", ""))) return 54
        return 0
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(
                    current[j - 1] + 1,
                    previous[j] + 1,
                    previous[j - 1] + cost
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    private fun looksLikeUrl(value: String): Boolean {
        if (value.contains("://")) return true
        return Regex("^[a-z0-9][a-z0-9-]*(\\.[a-z0-9-]+)+(/.*)?$").matches(value)
    }

    private fun normalize(input: String): String {
        var s = input.lowercase(Locale.ROOT)
        s = s.replace(Regex("[^\\p{L}\\p{N}\\p{M}\\s.]+"), " ")
        s = s.replace(Regex("\\s+dot\\s+"), ".")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s.trim('.')
    }

    private companion object {
        val openTriggers = setOf(
            "open", "launch", "start", "run", "kholo", "khol", "kholiye", "kholna",
            "chalao", "chala", "chalu", "chalaen", "chalo", "shuru",
            "jao", "jaao", "jaiye", "jana",
            "खोलो", "खोल", "खोलिए", "चलाओ", "चला", "चालू", "शुरू", "ओपन", "जाओ", "जाएं"
        )

        val fillers = setOf(
            "the", "a", "an", "app", "application", "please", "pls", "plz", "for",
            "me", "my", "zara", "ab", "hi", "hey", "lushi", "mera", "meri", "mujhe",
            "ek", "ko", "se", "ka", "ki", "ke", "karo", "kar", "kardo", "do", "de",
            "dena", "dijiye", "करो", "कर", "दो", "दीजिए", "कृपया", "मेरा", "मेरी",
            "मुझे", "एक", "को", "से", "का", "की", "के", "hai", "है"
        )

        val bajeAskWords = setOf(
            "kitne", "kitna", "kya", "kaun", "batao", "bata", "bataiye",
            "what", "current", "abhi", "now",
            "क्या", "कितने", "कितना", "बताओ", "बता", "अभी"
        )
        val flashlightWords = setOf(
            "torch", "flashlight", "flash", "batti", "टॉर्च", "बत्ती", "फ्लैशलाइट"
        )
        val onWords = setOf("on", "chalu", "chala", "jalao", "जलाओ", "चालू", "ऑन")
        val offWords = setOf(
            "off", "band", "bujhao", "buijhao", "बंद", "बुझाओ", "ऑफ"
        )
        val volumeWords = setOf(
            "volume", "awaaz", "awaz", "sound", "आवाज", "आवाज़", "वॉल्यूम", "ध्वनि"
        )
        val upWords = setOf(
            "up", "badhao", "badha", "increase", "raise", "loud", "louder",
            "tez", "तेज", "बढ़ाओ", "बढ़ा", "ऊपर"
        )
        val downWords = setOf(
            "down", "kam", "decrease", "lower", "ghatao", "kam karo",
            "कम", "घटाओ", "नीचे"
        )
        val muteWords = setOf("mute", "silent", "band", "बंद", "म्यूट")
        val searchWords = setOf(
            "search", "google", "dhundo", "dhoondo", "khojo", "सर्च", "गूगल",
            "खोजो", "ढूंढो", "ढूँढो", "likho", "likh", "likhna", "type",
            "लिखो", "टाइप", "ढूंढ", "dhundh"
        )
        val playWords = setOf("play", "bajao", "baja", "बजाओ", "बजा", "सुनाओ")
        val playNoise = setOf(
            "on", "youtube", "यूट्यूब", "song", "music", "gaana", "गाना",
            "video", "वीडियो", "par", "pe", "please"
        )
        val mediaOnlyWords = setOf(
            "pause", "resume", "next", "previous", "prev", "skip", "stop",
            "band", "बंद", "roko", "रोको", "अगला", "पिछला"
        )
        val mediaNouns = setOf(
            "song", "gaana", "gana", "music", "video", "गाना", "संगीत", "वीडियो"
        )
        val scrollDownWords = setOf(
            "down", "neeche", "niche", "aage", "नीचे", "आगे"
        )
        val scrollUpWords = setOf(
            "up", "upar", "oopar", "ऊपर", "उपर"
        )
        val tapWords = setOf(
            "tap", "tapkan", "taap", "tech", "tach", "tack", "takh", "touch",
            "click", "press", "dabao", "chhoo", "chhu", "टैप", "क्लिक", "दबाओ", "छू"
        )
        val namedButtons = setOf(
            "like", "laik", "lik", "pasand", "dislike", "subscribe", "subscribed",
            "share", "comment", "comments", "save", "download", "send", "reply",
            "notification", "notifications", "bell", "menu", "profile",
            "लाइक", "सब्सक्राइब", "शेयर", "कमेंट", "मेन्यू"
        )
        val buttonWords = setOf("button", "buttons", "btn", "बटन")
        val firstWords = setOf(
            "pehla", "pehle", "first", "top", "पहला", "पहले"
        )
        val centerWords = setOf(
            "center", "centre", "middle", "beech", "बीच", "मध्य"
        )
        val topWords = setOf("top", "upar", "oopar", "ऊपर", "उपर")
        val bottomWords = setOf(
            "bottom", "neeche", "niche", "नीचे", "तल"
        )
        val leftWords = setOf(
            "left", "baaye", "baayen", "baai", "बाएं", "बायें"
        )
        val rightWords = setOf(
            "right", "daaye", "daayen", "daai", "दाएं", "दायें"
        )
        val deleteStrongWords = setOf(
            "delete", "delet", "डिलीट", "डिलेट", "डिलीट करें", "mitao", "mita",
            "mitado", "मिटाओ", "मिटा", "मिटाएं", "मिटायें", "hatao", "hatado",
            "हटाओ", "हटा", "हटाएं", "हटायें", "erase", "bhulao", "bhula"
        )
        val deleteObjects = setOf(
            "file", "files", "folder", "folders", "photo", "photos", "foto",
            "photu", "photto", "phote", "image", "images", "img", "pic",
            "pics", "picture", "pictures", "video", "videos", "vidio", "vdo",
            "this", "isko", "ise", "isse", "ye", "yeh", "फोटो", "फ़ोटो",
            "फोटोस", "फ़ोटोस", "तस्वीर", "तस्वीरें", "चित्र", "वीडियो",
            "विडियो", "वीडियोस", "फाइल", "फ़ाइल", "फाइलें", "फ़ाइलें",
            "फोल्डर", "इमेज", "इमेजेस", "पिक्चर", "इसे", "ये"
        )
        val likeContextWords = setOf(
            "like", "laik", "lik", "pasand", "dislike", "unlike", "subscribe",
            "पसंद", "लाइक", "नापसंद"
        )
        val massDeleteWords = setOf(
            "all", "sab", "sabhi", "saare", "sare", "sari", "everything",
            "सब", "सभी", "सारे", "सारी"
        )
        val cancelWords = setOf(
            "cancel", "nahi", "nahin", "no", "radd", "रद्द", "नहीं", "ना"
        )
        val confirmWords = setOf(
            "confirm", "yes", "haan", "han", "ha", "ok", "okay", "theek",
            "thik", "हाँ", "हां", "ठीक", "ओके"
        )
        val deleteLabels = listOf(
            "delete", "delete file", "delete photo", "delete video", "remove",
            "remove photo", "remove video", "delete image", "delete picture",
            "move to trash", "trash", "erase", "डिलीट", "डिलीट करें",
            "मिटाएं", "हटाएं", "हटाओ", "मिटाओ"
        )
        val deleteMenuLabels = listOf(
            "more options", "more", "options", "menu", "overflow"
        )
        val deleteConfirmLabels = listOf(
            "delete", "delete forever", "move to trash", "remove", "yes",
            "ok", "confirm", "हाँ", "हां", "ठीक है", "डिलीट", "मिटाएं", "हटाएं"
        )
        val buttonAliases = mapOf(
            "thumbs down" to "Dislike",
            "thumbs up" to "Like",
            "नापसंद करें" to "Dislike",
            "नापसंद" to "Dislike",
            "पसंद करें" to "Like",
            "पसंद" to "Like",
            "सब्सक्राइब करें" to "Subscribe",
            "सदस्यता" to "Subscribe",
            "साझा करें" to "Share",
            "साझा" to "Share",
            "टिप्पणियाँ" to "Comment",
            "टिप्पणी" to "Comment",
            "सहेजें" to "Save",
            "डाउनलोड" to "Download",
            "भेजें" to "Send",
            "जवाब" to "Reply",
            "सूचनाएं" to "Notifications",
            "like" to "Like",
            "laik" to "Like",
            "lik" to "Like",
            "pasand" to "Like",
            "लाइक" to "Like",
            "dislike" to "Dislike",
            "subscribe" to "Subscribe",
            "subscribed" to "Subscribed",
            "सब्सक्राइब" to "Subscribe",
            "share" to "Share",
            "शेयर" to "Share",
            "comment" to "Comment",
            "comments" to "Comments",
            "कमेंट" to "Comment",
            "search" to "Search",
            "सर्च" to "Search",
            "menu" to "Menu",
            "more" to "More options",
            "options" to "More options",
            "play" to "Play",
            "pause" to "Pause",
            "next" to "Next",
            "skip" to "Skip",
            "profile" to "Profile",
            "account" to "Account",
            "प्रोफाइल" to "Profile",
            "notification" to "Notifications",
            "notifications" to "Notifications",
            "bell" to "Notifications",
            "save" to "Save",
            "download" to "Download",
            "settings" to "Settings",
            "सेटिंग्स" to "Settings",
            "back" to "Back",
            "home" to "Home",
            "close" to "Close",
            "send" to "Send",
            "reply" to "Reply",
            "call" to "Call",
            "camera" to "Camera"
        )
        val nextWords = setOf("next", "skip", "अगला")
        val prevWords = setOf("previous", "prev", "back", "पिछला")
        val homeWords = setOf("home", "ghar", "घर", "homescreen", "launcher")
        val closeWords = setOf(
            "close", "band", "exit", "quit", "kill", "nikal", "niklo", "nikle",
            "nikalte", "nikalna", "nikalo", "bahar",
            "बंद", "क्लोज", "बाहर", "निकल", "निकलो", "निकलते", "निकलना"
        )
        val weakCloseWords = setOf("band", "बंद")
        val selfCloseNames = setOf(
            "lushi", "lushee", "lusi", "लुशी", "लूशी", "लुसी"
        )
        val nonCloseBandTargets = setOf(
            "wifi", "wi", "fi", "wlan", "bluetooth", "internet", "data",
            "hotspot", "network", "cellular", "mobile", "airplane", "flight",
            "location", "gps", "nfc", "volume", "sound", "awaaz", "awaz",
            "torch", "flashlight", "flash", "notification", "notifications",
            "alarm", "timer", "वाईफाई", "वाईफ़ाई", "ब्लूटूथ", "इंटरनेट",
            "डेटा", "हॉटस्पॉट", "नेटवर्क", "लोकेशन", "जीपीएस", "वॉल्यूम",
            "आवाज", "टॉर्च", "फ्लैशलाइट", "नोटिफिकेशन", "अलार्म"
        )
        val strongCloseWords = setOf(
            "close", "exit", "quit", "kill", "nikal", "niklo", "nikle",
            "nikalte", "nikalna", "nikalo", "bahar",
            "क्लोज", "बाहर", "निकल", "निकलो", "निकलते", "निकलना"
        )
        val closeObjects = setOf(
            "app", "this", "current", "application", "ye", "ise", "isko",
            "इसे", "ये", "यह", "ऐप", "एप", "एप्लिकेशन", "ऐप्लिकेशन"
        )
        val backWords = setOf(
            "back", "wapas", "wapis", "peeche", "piche", "पीछे", "वापस"
        )
        val recentsWords = setOf("recent", "recents", "हाल", "रीसेंट", "हालिया")
        val goWords = setOf(
            "go", "jao", "jaao", "chalo", "le", "चलो", "जाओ", "जाएं", "जाना"
        )
        val youtubeNoise = setOf(
            "youtube", "यूट्यूब", "play", "bajao", "baja", "बजाओ", "बजा",
            "on", "par", "pe", "song", "music", "gaana", "गाना", "video", "वीडियो",
            "search", "dhundo", "dhoondo", "khojo", "खोजो",
            "likho", "likh", "likhna", "type", "dikhao", "dikha"
        )

        val vagueQueries = setOf(
            "kuchh", "kuch", "kuchh bhi", "kuch bhi", "something", "anything",
            "kya", "what"
        )
        val otherAppWords = setOf(
            "dusra", "doosra", "dusre", "doosre", "other", "another", "next",
            "agla", "agli", "different"
        )
        val appWords = setOf("app", "application", "jagah", "screen", "me", "par")

        val youtubePackages = setOf(
            "com.google.android.youtube", "com.google.android.youtube.tv"
        )
        val youtubeMusicPackages = setOf("com.google.android.apps.youtube.music")
        val playStorePackages = setOf("com.android.vending")
        val mapPackages = setOf(
            "com.google.android.apps.maps", "com.google.android.apps.nbu.map"
        )
        val browserPackages = setOf(
            "com.android.chrome", "org.mozilla.firefox", "com.brave.browser",
            "com.microsoft.emmx", "com.sec.android.app.sbrowser",
            "com.mi.globalbrowser", "com.android.browser", "com.opera.browser"
        )
        const val YOUTUBE_PKG = "com.google.android.youtube"
        const val YOUTUBE_MUSIC_PKG = "com.google.android.apps.youtube.music"

        val nativeAliases = mapOf(
            "यूट्यूब" to "youtube",
            "व्हाट्सएप" to "whatsapp",
            "व्हाट्सऐप" to "whatsapp",
            "इंस्टाग्राम" to "instagram",
            "फेसबुक" to "facebook",
            "कैमरा" to "camera",
            "गैलरी" to "gallery",
            "सेटिंग्स" to "settings",
            "सेटिंग" to "settings",
            "क्रोम" to "chrome",
            "मैप्स" to "maps",
            "मैप" to "maps",
            "जीमेल" to "gmail",
            "स्पॉटिफाई" to "spotify",
            "नेटफ्लिक्स" to "netflix",
            "टेलीग्राम" to "telegram",
            "स्नैपचैट" to "snapchat",
            "टिकटॉक" to "tiktok",
            "फोन" to "phone",
            "कैलकुलेटर" to "calculator",
            "घड़ी" to "clock",
            "फाइल्स" to "files",
            "म्यूजिक" to "music",
            "कॉन्टैक्ट्स" to "contacts",
            "मैसेज" to "messages",
            "कैलेंडर" to "calendar",
            "फोटो" to "photos",
            "फोटोज" to "photos",
            "गूगल" to "google",
            "प्ले स्टोर" to "play store",
            "इंस्टाग्राम" to "instagram"
        )

        val shortAliases = mapOf(
            "yt" to "youtube",
            "yt music" to "youtube music",
            "ytmusic" to "youtube music",
            "wa" to "whatsapp",
            "wp" to "whatsapp",
            "insta" to "instagram",
            "ig" to "instagram",
            "fb" to "facebook",
            "msg" to "messages",
            "sms" to "messages",
            "gpay" to "google pay",
            "googlepay" to "google pay",
            "playstore" to "play store",
            "ps" to "play store",
            "tg" to "telegram",
            "cam" to "camera",
            "calc" to "calculator",
            "maps" to "maps"
        )
    }
}
