package com.photophonograph.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.format.Formatter
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import java.util.Locale

internal val paperColor = Color.rgb(247, 245, 239)
internal val inkColor = Color.rgb(25, 40, 34)
internal val mutedColor = Color.rgb(70, 88, 80)
internal val accentColor = Color.rgb(20, 90, 74)
internal val accentContainer = Color.rgb(220, 234, 227)
internal val viewerColor = Color.rgb(21, 28, 26)

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

internal fun Context.formatFileBytes(bytes: Long) = Formatter.formatFileSize(this, bytes).uppercase()

internal fun Context.rounded(color: Int, radius: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
}

internal fun Context.label(value: String, size: Float, color: Int = inkColor, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

internal fun View.applySystemInsets() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
        insets
    }
    ViewCompat.requestApplyInsets(this)
}

internal fun Context.actionButton(title: String, click: () -> Unit) = MaterialButton(this, null,
    com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
    text = title
    isAllCaps = false
    minimumHeight = dp(48)
    minHeight = dp(48)
    insetTop = 0
    insetBottom = 0
    setOnClickListener { click() }
}

internal fun Context.iconButton(icon: Int, description: String, foreground: Int, background: Int, click: () -> Unit) =
    ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(foreground)
        contentDescription = description
        this.background = RippleDrawable(
            ColorStateList.valueOf(if (foreground == Color.WHITE) 0x33FFFFFF else 0x22000000),
            rounded(background, 24),
            rounded(Color.WHITE, 24),
        )
        setOnClickListener { click() }
    }

internal fun Context.showActions(title: String, actions: List<Pair<String, () -> Unit>>) {
    val dialog = BottomSheetDialog(this)
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(16))
        addView(label(title, 20f, bold = true))
        actions.forEach { (name, action) ->
            addView(actionButton(name) {
                dialog.dismiss()
                action()
            }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })
        }
    }
    dialog.setContentView(ScrollView(this).apply { addView(column) })
    dialog.behavior.skipCollapsed = true
    dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
    dialog.show()
}

internal fun audioTime(milliseconds: Long): String {
    val total = milliseconds / 1000
    return if (total >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
    else String.format(Locale.ROOT, "%02d:%02d", total / 60, total % 60)
}

internal fun LibraryPhoto.audioSummary() = when {
    !hasAudio -> "未录音"
    transcriptStatus == TranscriptStatus.PENDING -> audioTime(durationMs) + " · 待转写"
    transcriptStatus == TranscriptStatus.FAILED -> audioTime(durationMs) + " · 未识别字幕"
    else -> audioTime(durationMs)
}
