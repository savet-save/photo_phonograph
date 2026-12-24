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
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.audio.CaptionNumberStyle
import com.photophonograph.app.audio.DEFAULT_SEEK_SPEED
import com.photophonograph.app.ui.CameraMode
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
        InfoPage(requireContext(), getString(R.string.settings)) { findNavController().popBackStack() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val page = view as InfoPage
        val context = view.context
        val app = requireActivity().application as PhotoApp
        val cache = app.cache
        val scope = viewLifecycleOwner.lifecycleScope

        page.heading(context.getString(R.string.settings_playback))
        val speeds = listOf(1.5f, DEFAULT_SEEK_SPEED, 3f, 4f)
        fun speedLabel(speed: Float) = context.getString(R.string.speed_multiplier, speed.toString().removeSuffix(".0"))
        fun speedTitle() = context.getString(R.string.fast_forward_current, speedLabel(model.seekSpeed))
        val playbackSpeed = context.actionButton(speedTitle()) {}.apply { id = R.id.playback_seek_speed }
        page.body.addView(
            context.label(context.getString(R.string.fast_forward_help), 14f, mutedColor),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )
        page.body.addView(playbackSpeed, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
        playbackSpeed.setOnClickListener {
            MaterialAlertDialogBuilder(context)
                .setTitle(context.getString(R.string.fast_forward_speed))
                .setSingleChoiceItems(speeds.map(::speedLabel).toTypedArray(), speeds.indexOf(model.seekSpeed)) { dialog, index ->
                    model.seekSpeed = speeds[index]
                    playbackSpeed.text = speedTitle()
                    dialog.dismiss()
                }
                .setNegativeButton(context.getString(R.string.cancel), null)
                .show()
        }

        page.heading(context.getString(R.string.settings_transcription), topMargin = 28)
        fun numberStyleTitle() = context.getString(R.string.caption_number_current, context.getString(app.captionNumberStyle.label))
        val numberStyle = context.actionButton(numberStyleTitle()) {}.apply { id = R.id.caption_number_style }
        page.body.addView(
            context.label(context.getString(R.string.caption_number_help), 14f, mutedColor),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )
        page.body.addView(numberStyle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
        numberStyle.setOnClickListener {
            val choices = CaptionNumberStyle.entries
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.caption_number_style)
                .setSingleChoiceItems(choices.map { context.getString(it.label) }.toTypedArray(),
                    choices.indexOf(app.captionNumberStyle)) { dialog, index ->
                    app.captionNumberStyle = choices[index]
                    numberStyle.text = numberStyleTitle()
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        page.heading(context.getString(R.string.camera_mode), topMargin = 28)
        fun cameraModeTitle() = context.getString(R.string.camera_mode_current, context.getString(model.cameraMode.label))
        val cameraMode = context.actionButton(cameraModeTitle()) {}
        page.body.addView(
            context.label(context.getString(R.string.system_camera_help), 14f, mutedColor),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )
        page.body.addView(cameraMode, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
        cameraMode.setOnClickListener {
            val choices = CameraMode.entries
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.camera_mode)
                .setSingleChoiceItems(choices.map { context.getString(it.label) }.toTypedArray(),
                    choices.indexOf(model.cameraMode)) { dialog, index ->
                    model.cameraMode = choices[index]
                    cameraMode.text = cameraModeTitle()
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        page.heading(context.getString(R.string.settings_storage), topMargin = 28)
        page.body.addView(
            context.label(context.getString(R.string.cache_cleanup_description), 14f, mutedColor),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )
        val size = context.label(context.getString(R.string.cache_calculating), 16f, bold = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fun showSize(bytes: Long) {
            size.text = context.getString(R.string.cache_clearable, context.formatFileBytes(bytes))
        }
        page.body.addView(size, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
        val clear = context.actionButton(context.getString(R.string.cache_clear)) {}.apply {
            id = R.id.clear_cache
            isEnabled = false
        }
        page.body.addView(clear, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
        clear.setOnClickListener {
            clear.isEnabled = false
            size.text = context.getString(R.string.cache_clearing)
            scope.launch {
                val result = cache.clear()
                showSize(result.remainingBytes)
                val freed = context.formatFileBytes(result.freedBytes)
                model.message(when {
                    result.remainingBytes > 0 -> context.getString(R.string.cache_partially_cleared, freed)
                    result.freedBytes > 0 -> context.getString(R.string.cache_cleared, freed)
                    else -> context.getString(R.string.cache_empty)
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
        return InfoPage(context, context.getString(R.string.about)) { findNavController().popBackStack() }.apply {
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
            body.addView(context.label(context.getString(R.string.about_description), 16f),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })
            heading(context.getString(R.string.open_source_license), topMargin = 28)
            body.addView(context.label(context.getString(R.string.license_notice), 14f, mutedColor),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
            heading(context.getString(R.string.offline_transcription_model), topMargin = 28)
            body.addView(context.label(context.getString(R.string.model_attribution), 14f, mutedColor),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
            body.addView(context.actionButton(context.getString(R.string.view_model_license), ::showModelLicense),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
            body.addView(context.actionButton(context.getString(R.string.github_project)) {
                openGitHub(Uri.parse(PROJECT_GITHUB_URL), context.getString(R.string.github_project_failed))
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
        }
    }

    @Suppress("DEPRECATION")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val context = view.context
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        val version = view.findViewById<TextView>(R.id.about_version)
        val versionText = context.getString(R.string.app_version, installed)
        val dotSize = context.dp(8)
        val updateDot = context.rounded(accentColor, 4).apply { setBounds(0, 0, dotSize, dotSize) }
        fun render(state: ReleaseUpdateViewModel.State) {
            val checking = state == ReleaseUpdateViewModel.State.Checking
            val available = state as? ReleaseUpdateViewModel.State.Available
            version.text = if (checking) context.getString(R.string.app_version_checking, installed) else versionText
            version.isEnabled = !checking
            version.setCompoundDrawablesRelative(null, null, updateDot.takeIf { available != null }, null)
            ViewCompat.setStateDescription(version, when {
                available != null -> context.getString(R.string.app_version_available, available.tag)
                checking -> context.getString(R.string.checking_updates)
                else -> context.getString(R.string.check_updates)
            })
        }
        version.setOnClickListener {
            val state = updates.state.value
            if (state is ReleaseUpdateViewModel.State.Available) {
                openGitHub(state.page, context.getString(R.string.github_release_failed))
            } else {
                updates.check(context.resources, installed, model::message)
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
        val notices = listOf(
            "zipformer-small-ctc-zh-int8.txt",
            "rbt3-int8.txt",
            "sherpa-onnx.txt",
            "rbt3-onnxruntime-headers.txt",
        ).map { name ->
            context.assets.open("licenses/$name").bufferedReader().use { it.readText().trim() }
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.model_license))
            .setMessage(notices.joinToString("\n\n"))
            .setPositiveButton(context.getString(R.string.close), null)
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
            addView(context.iconButton(R.drawable.ic_back, context.getString(R.string.back_to_album), inkColor, Color.TRANSPARENT, goBack),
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
