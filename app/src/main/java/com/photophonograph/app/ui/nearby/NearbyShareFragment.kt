package com.photophonograph.app.ui.nearby

import android.Manifest
import android.app.Dialog
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.zxing.common.BitMatrix
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.photophonograph.app.R
import com.photophonograph.app.ui.common.accentColor
import com.photophonograph.app.ui.common.accentContainer
import com.photophonograph.app.ui.common.actionButton
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.iconButton
import com.photophonograph.app.ui.common.inkColor
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.mutedColor
import com.photophonograph.app.ui.common.paperColor
import com.photophonograph.app.ui.common.rounded
import kotlinx.coroutines.launch

class NearbyShareFragment : Fragment() {
    private val model: NearbyShareViewModel by viewModels()
    private var confirmation: Dialog? = null
    private var displayedOffer: ShareInvite? = null

    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val qr = result.data?.getStringExtra(ShareScannerActivity.QR_TEXT)?.let(ShareQr::decode)
            if (qr?.isCurrent() == true) model.receiveQr(qr)
            else view?.let { Snackbar.make(it, "二维码已失效，请重新扫码", Snackbar.LENGTH_SHORT).show() }
        }
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openScanner()
        else view?.let { Snackbar.make(it, "允许使用相机后才能扫码，也可手动接收", Snackbar.LENGTH_LONG).show() }
    }

    private val wifiPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants[requiredPermission()] == true) model.start()
            else model.stop(if (Build.VERSION.SDK_INT >= 33) "请允许访问附近设备后重试"
                else "请允许访问精确位置后重试")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model.configure(arguments?.getStringArray(IDS).orEmpty().toList())
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(paperColor)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val context = requireContext()
        val sending = arguments?.getStringArray(IDS)?.isNotEmpty() == true

        val page = view as LinearLayout
        val toolbar = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), context.dp(8), context.dp(16), context.dp(8))
            addView(context.iconButton(R.drawable.ic_back, "返回", inkColor, Color.TRANSPARENT) {
                findNavController().popBackStack()
            }, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
            addView(context.label(if (sending) "附近分享" else getString(R.string.receive_phonograph_photos), 22f, bold = true).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            }, LinearLayout.LayoutParams(-1, -2).apply { marginStart = context.dp(8) })
        }
        page.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(24))
        }
        val width = if (resources.configuration.screenWidthDp > 680) context.dp(680) else -1
        page.addView(ScrollView(context).apply {
            addView(content, FrameLayout.LayoutParams(width, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }, LinearLayout.LayoutParams(-1, 0, 1f))

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.rounded(accentContainer, 22)
            setPadding(context.dp(20), context.dp(20), context.dp(20), context.dp(20))
        }.also { content.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        val status = context.label("", 19f, bold = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also(card::addView)
        val summary = context.label("", 15f, accentColor).also { card.addSpaced(it, 8) }
        val progress = LinearProgressIndicator(context).apply {
            setIndicatorColor(accentColor)
            trackColor = paperColor
            isIndeterminate = true
        }.also { card.addSpaced(it, 16) }
        val qrCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = context.rounded(Color.WHITE, 22)
            setPadding(context.dp(16), context.dp(18), context.dp(16), context.dp(18))
        }.also { content.addSpaced(it, 14) }
        qrCard.addView(context.label("让对方扫码接收", 17f, bold = true))
        val qrCode = ShareQrView(context)
        val qrSize = context.dp((resources.configuration.screenWidthDp - 72).coerceIn(120, 236))
        qrCard.addView(qrCode, LinearLayout.LayoutParams(qrSize, qrSize).apply { topMargin = context.dp(8) })
        qrCard.addView(context.label("对方打开「${getString(R.string.receive_phonograph_photos)}」 → 「扫码接收」", 14f, mutedColor).apply {
            gravity = Gravity.CENTER
        })
        var displayedQr: ShareQr? = null

        val scan = MaterialButton(context).apply {
            text = "扫码接收"
            isAllCaps = false
            minHeight = context.dp(52)
            backgroundTintList = android.content.res.ColorStateList.valueOf(accentColor)
            setTextColor(Color.WHITE)
            setOnClickListener { requestScanner() }
        }.also { content.addSpaced(it, 16) }

        val deviceTitle = context.label("附近设备", 16f, bold = true).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }.also { content.addSpaced(it, 22) }
        val devices = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }.also { content.addSpaced(it, 4) }
        val actions = LinearLayout(context).apply {
            gravity = Gravity.END
            orientation = LinearLayout.VERTICAL
        }.also { content.addSpaced(it, 20) }
        val cancel = context.actionButton("取消") { model.stop() }.also { actions.addSpaced(it, 0) }
        val retry = context.actionButton("重试") { startWithPermission() }.also { actions.addSpaced(it, 0) }
        val album = context.actionButton("查看我的相册") {
            findNavController().popBackStack(R.id.libraryFragment, false)
        }.also { actions.addSpaced(it, 8) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { state ->
                    status.text = if (state.qr != null) "等待对方接收" else state.status
                    summary.text = state.offer?.let(::summaryText)
                    summary.isVisible = state.offer != null
                    cancel.isVisible = !state.finished
                    retry.isVisible = state.restartable
                    album.isVisible = !sending && state.completed > 0 && state.finished
                    qrCard.isVisible = state.qr != null
                    if (displayedQr != state.qr) {
                        displayedQr = state.qr
                        qrCode.modules = state.qr?.matrix()
                    }
                    scan.isVisible = state.waitingForSender
                    progress.isVisible = !state.finished && state.confirmation == null &&
                        state.peers.isEmpty() && state.qr == null && !state.waitingForSender
                    deviceTitle.isVisible = state.peers.isNotEmpty()
                    devices.isVisible = state.peers.isNotEmpty()
                    devices.removeAllViews()
                    state.peers.forEach { peer ->
                        devices.addSpaced(context.actionButton(peer.deviceName.ifBlank { "附近设备" }) {
                            model.connect(peer)
                        }.apply {
                            gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        }, 8)
                    }
                    renderConfirmation(state.confirmation)
                }
            }
        }
        if (model.needsInitialStart()) startWithPermission()
    }

    override fun onDestroyView() {
        confirmation?.dismiss()
        confirmation = null
        displayedOffer = null
        super.onDestroyView()
    }

    private fun LinearLayout.addSpaced(child: View, top: Int) {
        addView(child, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(top) })
    }

    private fun requestScanner() {
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) openScanner()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun openScanner() {
        if (model.state.value.waitingForSender) {
            scanner.launch(Intent(requireContext(), ShareScannerActivity::class.java))
        }
    }

    private fun startWithPermission() {
        if (!requireContext().packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            model.stop("此设备不支持 Wi-Fi Direct")
            return
        }
        val permission = requiredPermission()
        if (ContextCompat.checkSelfPermission(requireContext(), permission) == PackageManager.PERMISSION_GRANTED) {
            model.start()
        } else {
            val permissions = if (Build.VERSION.SDK_INT in 31..32) {
                arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, permission)
            } else {
                arrayOf(permission)
            }
            wifiPermission.launch(permissions)
        }
    }

    private fun requiredPermission() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION

    private fun summaryText(offer: ShareInvite) =
        "${offer.count} 张照片 · 约 ${Formatter.formatFileSize(requireContext(), offer.bytes)}"

    private fun renderConfirmation(offer: ShareInvite?) {
        if (offer == displayedOffer) return
        confirmation?.dismiss()
        confirmation = null
        displayedOffer = offer
        if (offer == null) return
        confirmation = MaterialAlertDialogBuilder(requireContext())
            .setTitle("接收照片？")
            .setMessage("来自「${offer.name}」\n${summaryText(offer)}\n将保存到应用内的「我的相册」。")
            .setNegativeButton("取消") { _, _ -> if (model.answer(false)) startWithPermission() }
            .setPositiveButton("接收") { _, _ -> if (model.answer(true)) startWithPermission() }
            .setOnCancelListener { if (model.answer(false)) startWithPermission() }
            .show()
    }

    companion object {
        internal const val IDS = "photoIds"
    }
}

private class ShareQrView(context: android.content.Context) : View(context) {
    private val paint = Paint().apply { color = Color.BLACK }
    var modules: BitMatrix? = null
        set(value) {
            field = value
            invalidate()
        }

    init {
        contentDescription = "附近分享二维码"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val matrix = modules ?: return
        val size = minOf(width, height) / matrix.width
        if (size == 0) return
        val left = (width - matrix.width * size) / 2
        val top = (height - matrix.height * size) / 2
        for (row in 0 until matrix.height) {
            for (column in 0 until matrix.width) {
                if (matrix[column, row]) {
                    val x = (left + column * size).toFloat()
                    val y = (top + row * size).toFloat()
                    canvas.drawRect(x, y, x + size, y + size, paint)
                }
            }
        }
    }
}
