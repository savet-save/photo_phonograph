package com.photophonograph.app.ui.info

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.audio.DEFAULT_SEEK_SPEED
import com.photophonograph.app.ui.EditorViewModel
import com.photophonograph.app.ui.common.accentColor
import com.photophonograph.app.ui.common.actionButton
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.iconButton
import com.photophonograph.app.ui.common.inkColor
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.mutedColor
import com.photophonograph.app.ui.common.paperColor
import com.photophonograph.app.ui.common.rounded
import com.photophonograph.app.utils.formatFileBytes
import kotlinx.coroutines.launch

class SettingsFragment : Fragment() {
    private val model: EditorViewModel by activityViewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        InfoPage(requireContext(), "设置") { findNavController().popBackStack() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val page = view as InfoPage
        val context = view.context
        val cache = (requireActivity().application as PhotoApp).cache
        val scope = viewLifecycleOwner.lifecycleScope

        page.heading("录音")
        page.body.addView(MaterialSwitch(context).apply {
            id = R.id.confirm_overwrite
            text = "重录前确认覆盖"
            setTextColor(inkColor)
            minHeight = context.dp(48)
            isChecked = model.confirmRecordingOverwrite
            setOnCheckedChangeListener { _, enabled -> model.setConfirmRecordingOverwrite(enabled) }
        }, LinearLayout.LayoutParams(-1, -2))
        page.body.addView(context.label("再次录音时，先确认是否覆盖已有录音和字幕。", 14f, mutedColor))

        page.heading("播放", topMargin = 28)
        val speeds = listOf(1.5f, DEFAULT_SEEK_SPEED, 3f, 4f)
        fun speedLabel(speed: Float) = speed.toString().removeSuffix(".0") + "x"
        fun speedTitle() = "快进／快退速度 · " + speedLabel(model.seekSpeed)
        val playbackSpeed = context.actionButton(speedTitle()) {}.apply { id = R.id.playback_seek_speed }
        page.body.addView(playbackSpeed, LinearLayout.LayoutParams(-2, -2))
        playbackSpeed.setOnClickListener {
            MaterialAlertDialogBuilder(context)
                .setTitle("快进／快退速度")
                .setSingleChoiceItems(speeds.map(::speedLabel).toTypedArray(), speeds.indexOf(model.seekSpeed)) { dialog, index ->
                    model.seekSpeed = speeds[index]
                    playbackSpeed.text = speedTitle()
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        page.heading("存储", topMargin = 28)
        val size = context.label("正在计算可清理缓存…", 16f, bold = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fun showSize(bytes: Long) {
            size.text = "可清理缓存 · " + context.formatFileBytes(bytes)
        }
        page.body.addView(size, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
        page.body.addView(context.label("清理临时文件和用于分享的副本。", 14f, mutedColor).apply {
            setPadding(0, context.dp(5), 0, 0)
        })
        val clear = context.actionButton("清理缓存") {}.apply {
            id = R.id.clear_cache
            isEnabled = false
        }
        page.body.addView(clear, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
        clear.setOnClickListener {
            clear.isEnabled = false
            size.text = "正在清理缓存…"
            scope.launch {
                val result = cache.clear()
                showSize(result.remainingBytes)
                val freed = context.formatFileBytes(result.freedBytes)
                model.message(when {
                    result.remainingBytes > 0 -> "已释放 " + freed + "，还有部分缓存可重试清理"
                    result.freedBytes > 0 -> "已清理 " + freed
                    else -> "缓存已清空"
                })
                clear.isEnabled = true
            }
        }
        scope.launch {
            showSize(cache.clearableBytes())
            clear.isEnabled = true
        }
    }
}

class AboutFragment : Fragment() {
    private val model: EditorViewModel by activityViewModels()
    private val updates: ReleaseUpdateViewModel by activityViewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        val context = requireContext()
        return InfoPage(context, "关于") { findNavController().popBackStack() }.apply {
            heading(context.getString(R.string.app_name))
            body.addView(context.label("", 14f, accentColor).apply {
                id = R.id.about_version
                minHeight = context.dp(48)
                gravity = Gravity.CENTER_VERTICAL
                compoundDrawablePadding = context.dp(8)
                setPaddingRelative(0, 0, context.dp(12), 0)
                isFocusable = true
                val ripple = TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                setBackgroundResource(ripple.resourceId)
            },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(8) })
            body.addView(context.label("为照片录音，在设备上离线转写，并分享包含录音和字幕的原图。", 16f),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })
            heading("开源许可", topMargin = 28)
            body.addView(context.label("BSD 3-Clause License\n© 2026 savet-save", 14f, mutedColor),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
            heading("离线转写模型", topMargin = 28)
            body.addView(context.label("中文 Zipformer Small CTC · INT8 ONNX\n发布者 csukuangfj · Apache-2.0", 14f, mutedColor),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
            body.addView(context.actionButton("查看模型来源与许可证", ::showModelLicense),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
            body.addView(context.actionButton("GitHub 项目主页") {
                openGitHub(Uri.parse(PROJECT_GITHUB_URL), "无法打开 GitHub 项目主页")
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
        }
    }

    @Suppress("DEPRECATION")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val context = view.context
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        val version = view.findViewById<TextView>(R.id.about_version)
        val versionText = "版本 " + installed
        val dotSize = context.dp(8)
        val updateDot = context.rounded(accentColor, 4).apply { setBounds(0, 0, dotSize, dotSize) }
        fun render(state: ReleaseUpdateViewModel.State) {
            val checking = state == ReleaseUpdateViewModel.State.Checking
            val available = state as? ReleaseUpdateViewModel.State.Available
            version.text = if (checking) versionText + " · 检查中…" else versionText
            version.isEnabled = !checking
            version.setCompoundDrawablesRelative(null, null, updateDot.takeIf { available != null }, null)
            ViewCompat.setStateDescription(version, when {
                available != null -> "可更新至 " + available.tag
                checking -> "正在检查更新"
                else -> "点击检查更新"
            })
        }
        version.setOnClickListener {
            val state = updates.state.value
            if (state is ReleaseUpdateViewModel.State.Available) {
                openGitHub(state.page, "无法打开 GitHub 发布页")
            } else {
                updates.check(installed, model::message)
            }
        }
        render(updates.state.value)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { updates.state.collect(::render) }
        }
    }

    private fun openGitHub(page: Uri, errorMessage: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, page))
        } catch (_: ActivityNotFoundException) {
            model.message(errorMessage)
        }
    }

    private fun showModelLicense() {
        val context = requireContext()
        val notice = context.assets.open("licenses/zipformer-small-ctc-zh-int8.txt").bufferedReader().use { it.readText() }
        val license = context.assets.open("licenses/sherpa-onnx.txt").bufferedReader().use { it.readText() }
        MaterialAlertDialogBuilder(context)
            .setTitle("模型来源与许可证")
            .setMessage(notice.trimEnd() + "\n\n" + license.trim())
            .setPositiveButton("关闭", null)
            .show()
            .findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }
}

private class InfoPage(context: Context, title: String, goBack: () -> Unit) : LinearLayout(context) {
    val body = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(24))
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(paperColor)
        val toolbar = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), context.dp(8), context.dp(16), context.dp(8))
            addView(context.iconButton(R.drawable.ic_back, "返回相册", inkColor, Color.TRANSPARENT, goBack),
                LayoutParams(context.dp(48), context.dp(48)))
            addView(context.label(title, 22f, bold = true).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            }, LayoutParams(-1, -2).apply { marginStart = context.dp(8) })
        }
        addView(toolbar, LayoutParams(-1, -2))
        val width = if (resources.configuration.screenWidthDp > 680) context.dp(680) else -1
        addView(ScrollView(context).apply {
            addView(body, FrameLayout.LayoutParams(width, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }, LayoutParams(-1, 0, 1f))
    }

    fun heading(title: String, topMargin: Int = 0) {
        val spacing = context.dp(topMargin)
        body.addView(context.label(title, 20f, bold = true).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }, LayoutParams(-1, -2).apply { this.topMargin = spacing })
    }
}
