package com.lushi.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class ChatController(
    private val activity: Activity,
    private val container: LinearLayout,
    private val scroll: ScrollView,
    private val hint: TextView
) {
    private val density = activity.resources.displayMetrics.density
    private var userText: TextView? = null
    private var modelText: TextView? = null
    private var hintShown = true

    fun appendUser(text: String) {
        val view = userText ?: createBubble(true).also { userText = it }
        view.append(text)
        scrollDown()
    }

    fun appendModel(text: String) {
        val view = modelText ?: createBubble(false).also { modelText = it }
        view.append(text)
        scrollDown()
    }

    fun finalizeModel() {
        modelText = null
    }

    fun onTurnComplete() {
        userText = null
        modelText = null
    }

    fun onSessionStart() {
        userText = null
        modelText = null
    }

    fun onSessionEnd() {
        userText = null
        modelText = null
    }

    private fun hideHint() {
        if (hintShown) {
            hint.visibility = View.GONE
            hintShown = false
        }
    }

    fun appendImage(bitmap: Bitmap) {
        hideHint()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val label = TextView(activity).apply {
            text = "Lushi"
            textSize = 11f
            letterSpacing = 0.08f
            setTextColor(0x99FFFFFF.toInt())
            setPadding(dp(7), 0, dp(7), dp(4))
        }
        row.addView(label)
        val image = ImageView(activity).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxWidth = (activity.resources.displayMetrics.widthPixels * 0.80f).toInt()
            maxHeight = (activity.resources.displayMetrics.heightPixels * 0.50f).toInt()
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0x1AFFFFFF)
            }
            clipToOutline = true
            setPadding(dp(2), dp(2), dp(2), dp(2))
            elevation = dp(3).toFloat()
        }
        row.addView(image)
        container.addView(row)
        row.alpha = 0f
        row.translationY = dp(14).toFloat()
        row.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(240)
            .setInterpolator(DecelerateInterpolator())
            .start()
        scrollDown()
    }

    private fun createBubble(user: Boolean): TextView {
        hideHint()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (user) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val label = TextView(activity).apply {
            text = if (user) "You" else "Lushi"
            textSize = 11f
            letterSpacing = 0.08f
            setTextColor(if (user) 0xB3C9B8FF.toInt() else 0x99FFFFFF.toInt())
            setPadding(dp(7), 0, dp(7), dp(4))
            gravity = if (user) Gravity.END else Gravity.START
        }
        row.addView(label)
        val bubble = TextView(activity).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setBackgroundResource(if (user) R.drawable.bg_bubble_user else R.drawable.bg_bubble_model)
            maxWidth = (activity.resources.displayMetrics.widthPixels * 0.80f).toInt()
            setTextIsSelectable(true)
            elevation = dp(if (user) 5 else 3).toFloat()
        }
        row.addView(bubble)
        container.addView(row)
        row.alpha = 0f
        row.translationY = dp(14).toFloat()
        row.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(240)
            .setInterpolator(DecelerateInterpolator())
            .start()
        return bubble
    }

    private fun scrollDown() {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun dp(value: Int): Int = (value * density).toInt()
}
