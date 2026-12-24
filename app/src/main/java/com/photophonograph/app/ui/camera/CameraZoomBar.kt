package com.photophonograph.app.ui.camera

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import com.photophonograph.app.R
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.rounded
import java.text.NumberFormat

internal class CameraZoomBar(context: Context) : LinearLayout(context) {
    var onZoom: (Float) -> Unit = {}
    var onSystemWide: () -> Unit = {}

    private val format = NumberFormat.getNumberInstance(resources.configuration.locales[0]).apply {
        maximumFractionDigits = 1
    }
    private var buttons = emptyMap<Float, Button>()
    private var hasSystemWide = false

    init {
        isVisible = false
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
        background = InsetDrawable(context.rounded(0x50000000, 20), 0, context.dp(4), 0, context.dp(4))
        setPadding(0, 0, 0, 0)
    }

    fun render(presets: List<Float>, currentRatio: Float, offerSystemWide: Boolean) {
        if (buttons.keys.toList() != presets || hasSystemWide != offerSystemWide) {
            removeAllViews()
            hasSystemWide = offerSystemWide
            if (offerSystemWide) {
                addView(button(context.getString(R.string.camera_system_wide_description)) { onSystemWide() }.apply {
                    text = context.getString(R.string.camera_system_wide)
                    textSize = 12f
                })
            }
            buttons = presets.associateWith { ratio ->
                val label = format.format(ratio.toDouble())
                button(context.getString(R.string.camera_zoom_to, label)) { onZoom(ratio) }.also {
                    it.text = label
                    addView(it)
                }
            }
            isVisible = isNotEmpty()
        }
        val selected = selectedCameraZoomPreset(presets, currentRatio)
        buttons.forEach { (ratio, button) ->
            val active = selected == ratio
            if (button.isSelected != active) {
                button.isSelected = active
                val label = format.format(ratio.toDouble())
                button.text = if (active) context.getString(R.string.camera_zoom_ratio, label) else label
            }
        }
    }

    private fun button(description: String, click: () -> Unit) = Button(context).apply {
        contentDescription = description
        gravity = Gravity.CENTER
        isAllCaps = false
        textSize = 14f
        includeFontPadding = false
        stateListAnimator = null
        elevation = 0f
        minWidth = context.dp(48)
        minimumWidth = context.dp(48)
        minHeight = context.dp(48)
        minimumHeight = context.dp(48)
        val selected = intArrayOf(android.R.attr.state_selected)
        val highlight = StateListDrawable().apply {
            addState(selected, context.rounded(0x59000000, 18))
            addState(intArrayOf(), context.rounded(Color.TRANSPARENT, 18))
        }
        val ripple = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), highlight, context.rounded(Color.WHITE, 18))
        backgroundTintList = null
        background = InsetDrawable(ripple, context.dp(6))
        setPadding(context.dp(8), 0, context.dp(8), 0)
        setTextColor(ColorStateList(arrayOf(selected, intArrayOf()), intArrayOf(0xFFFFBE35.toInt(), Color.WHITE)))
        setShadowLayer(context.dp(2).toFloat(), 0f, 1f, 0x80000000.toInt())
        setOnClickListener { click() }
    }
}
