package com.photophonograph.app.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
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
import com.photophonograph.app.R
import com.photophonograph.app.data.library.AudioTrack
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.TranscriptStatus
import com.photophonograph.app.utils.audioTime
import java.text.DateFormat
import java.util.Date

internal val paperColor = Color.rgb(247, 245, 239)
internal val inkColor = Color.rgb(25, 40, 34)
internal val mutedColor = Color.rgb(70, 88, 80)
internal val accentColor = Color.rgb(20, 90, 74)
internal val accentContainer = Color.rgb(220, 234, 227)
internal val viewerColor = Color.rgb(21, 28, 26)

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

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

internal fun View.applySystemInsets(includeSystemBars: Boolean) {
    val insetTypes = WindowInsetsCompat.Type.displayCutout() or
        (if (includeSystemBars) WindowInsetsCompat.Type.systemBars() else 0)
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val safe = insets.getInsetsIgnoringVisibility(insetTypes)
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

internal fun Context.showActions(title: String, actions: List<Pair<String, () -> Unit>>, singleLine: Boolean = false) {
    val dialog = BottomSheetDialog(this)
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(16))
        addView(label(title, 20f, bold = true))
        actions.forEach { (name, action) ->
            addView(actionButton(name) {
                dialog.dismiss()
                action()
            }.apply {
                if (singleLine) {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })
        }
    }
    dialog.setContentView(ScrollView(this).apply { addView(column) })
    dialog.behavior.skipCollapsed = true
    dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
    dialog.show()
}

internal fun Context.chooseTrack(title: String, tracks: List<AudioTrack>, select: (AudioTrack) -> Unit) {
    when (tracks.size) {
        0 -> Unit
        1 -> select(tracks.single())
        else -> showActions(title, tracks.map { track ->
            track.displayName(this) to { select(track) }
        }, singleLine = true)
    }
}

internal fun AudioTrack.displayName(context: Context): String {
    val name = caption.title.trim().replace(Regex("\\s+"), " ").ifBlank {
        recordedAt?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
            ?: context.getString(R.string.recording_date_unknown)
    }
    return "$number. $name"
}

internal fun LibraryPhoto.audioSummary(context: Context): String {
    val tracks = tracks
    val summary = when (tracks.size) {
        0 -> return context.getString(R.string.not_recorded)
        1 -> audioTime(tracks.single().durationMs)
        else -> context.getString(R.string.track_count, tracks.size)
    }
    return when {
        tracks.any { it.status == TranscriptStatus.PENDING } -> context.getString(R.string.audio_summary_pending, summary)
        tracks.all { it.status == TranscriptStatus.FAILED } -> context.getString(R.string.audio_summary_unrecognized, summary)
        else -> summary
    }
}
