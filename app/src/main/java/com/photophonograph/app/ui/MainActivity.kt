package com.photophonograph.app.ui

import android.Manifest
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.os.bundleOf
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.navOptions
import androidx.navigation.fragment.FragmentNavigatorExtras
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.photo.PhotoContainer
import com.photophonograph.app.data.photo.PhotoFormat
import com.photophonograph.app.ui.album.LibraryFragment
import com.photophonograph.app.ui.common.applySystemInsets
import com.photophonograph.app.ui.common.chooseTrack
import com.photophonograph.app.ui.camera.CameraActivity
import com.photophonograph.app.ui.common.showActions
import com.photophonograph.app.ui.info.AboutFragment
import com.photophonograph.app.ui.info.SettingsFragment
import com.photophonograph.app.ui.viewer.PhotoViewerFragment
import com.photophonograph.app.ui.nearby.NearbyShareFragment
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private val model: EditorViewModel by viewModels()
    private val nav by lazy {
        (supportFragmentManager.findFragmentById(R.id.nav_host) as NavHostFragment).navController
    }
    private var staticCopyDialog: Dialog? = null
    private var recordingPhoto: String? = null
    private var recordingOverwriteId: String? = null
    private var exportPhoto: String? = null
    private var exportTrack: String? = null
    private var systemCapture: File? = null
    private val photoCache get() = (application as PhotoApp).cache
    private var photoViewerFullscreen = false

    private val picker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        model.openSelected(uris)
    }
    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { model.open(it) }
    }
    private val jpegDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg"), ::saveDocument)
    private val pngDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png"), ::saveDocument)
    private val videoDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("video/mp4"), ::saveDocument)
    private val phonographDocument = registerForActivityResult(ActivityResultContracts.CreateDocument(PhotoContainer.DOCUMENT_MIME), ::saveDocument)
    private val camera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == CameraActivity.SYSTEM_WIDE) {
            Toast.makeText(this, R.string.camera_system_wide_hint, Toast.LENGTH_LONG).show()
            launchSystemCamera()
        } else if (result.resultCode == RESULT_OK) {
            val data = result.data
            data?.getStringExtra(CameraActivity.PHOTO_PATH)?.let { path ->
                val file = File(path)
                val capturedAt = data.getLongExtra(CameraActivity.PHOTO_TAKEN_AT, 0L).takeIf { it > 0 }
                model.open(Uri.fromFile(file), file, capturedAt)
            }
        }
    }
    private val systemCamera = registerForActivityResult(object : ActivityResultContracts.TakePicture() {
        override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri("", input)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }) { saved ->
        val file = systemCapture
        systemCapture = null
        if (saved && file != null && file.isFile && file.length() > 0) {
            model.open(Uri.fromFile(file), file, file.lastModified().takeIf { it > 0 })
        } else {
            file?.let(photoCache::discard)
            if (saved) model.message(getString(R.string.system_camera_empty_photo))
        }
    }
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val photo = recordingPhoto
        val overwriteId = recordingOverwriteId
        recordingPhoto = null
        recordingOverwriteId = null
        if (allowed && photo != null) model.startRecording(photo, overwriteId)
        else if (!allowed) model.message(getString(R.string.microphone_permission_record))
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) launchCamera() else model.message(getString(R.string.camera_permission_capture))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        supportFragmentManager.fragmentFactory = PhotoFragmentFactory
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val root = findViewById<View>(R.id.main_root)
        val progress = findViewById<View>(R.id.import_progress)
        nav.addOnDestinationChangedListener { _, destination, _ ->
            photoViewerFullscreen = destination.id == R.id.photoViewerFragment
            root.applySystemInsets(includeSystemBars = !photoViewerFullscreen)
            updateSystemBars()
        }
        recordingPhoto = savedInstanceState?.getString("recordingPhoto")
        recordingOverwriteId = savedInstanceState?.getString("recordingOverwriteId")
        exportPhoto = savedInstanceState?.getString("exportPhoto")
        exportTrack = savedInstanceState?.getString("exportTrack")
        systemCapture = savedInstanceState?.getString("systemCapture")?.let(photoCache::restoreSystemCapture)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(model.importState, model.videoExports, ::Pair).collect { (state, exports) ->
                        progress.isVisible = state.loading || exports > 0
                        if (state.staticCopyName != null && staticCopyDialog == null) confirmStaticCopy(state.staticCopyName)
                    }
                }
                launch { model.events.collect { event ->
                    when (event) {
                        is EditorViewModel.Event.OpenPhotos -> showPhoto(event.ids.first(), event.ids)
                        is EditorViewModel.Event.Message -> Snackbar.make(root, event.text, Snackbar.LENGTH_SHORT).show()
                        is EditorViewModel.Event.Share -> share(event)
                    }
                } }
            }
        }
        if (savedInstanceState == null) openIncoming(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("recordingPhoto", recordingPhoto)
        outState.putString("recordingOverwriteId", recordingOverwriteId)
        outState.putString("exportPhoto", exportPhoto)
        outState.putString("exportTrack", exportTrack)
        outState.putString("systemCapture", systemCapture?.name)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openIncoming(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) updateSystemBars()
    }

    private fun updateSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val bars = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
        if (photoViewerFullscreen) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            controller.show(bars)
        }
    }

    internal var returningPhotoId: String? = null

    internal fun showPhoto(id: String, importOrder: List<String> = emptyList(), thumbnail: View? = null) {
        val arguments = bundleOf(PhotoViewerFragment.PHOTO_ID to id)
        arguments.putBoolean(PhotoViewerFragment.SHARED_PHOTO, thumbnail != null)
        if (importOrder.size > 1) arguments.putStringArray(PhotoViewerFragment.IMPORT_ORDER, importOrder.toTypedArray())
        val options = navOptions {
            popUpTo(R.id.libraryFragment)
            anim {
                enter = R.animator.album_page_fade_in
                exit = R.animator.album_page_fade_out
                popEnter = R.animator.album_page_fade_in
                popExit = R.animator.album_page_fade_out
            }
        }
        val extras = thumbnail?.let { FragmentNavigatorExtras(it to PhotoViewerFragment.photoTransitionName(id)) }
        nav.navigate(R.id.photoViewerFragment, arguments, options, extras)
    }

    internal fun addPhoto() {
        showActions(getString(R.string.add_photos), listOf(
            getString(R.string.pick_photos) to ::selectPhotos,
            getString(R.string.open_file) to {
                openDocument.launch(arrayOf("image/jpeg", "image/png", PhotoContainer.DOCUMENT_MIME, "application/octet-stream"))
            },
        ))
    }

    internal fun selectPhotos() {
        picker.launch(PickVisualMediaRequest.Builder()
            .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly)
            .setOrderedSelection(true)
            .build())
    }

    internal fun requestRecording(id: String, overwriteId: String?) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            model.startRecording(id, overwriteId)
        } else {
            recordingPhoto = id
            recordingOverwriteId = overwriteId
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    internal fun exportChoices(photo: LibraryPhoto) {
        val options = buildList {
            if (Build.VERSION.SDK_INT >= 29) add(getString(R.string.save_to_gallery) to { model.export(photo.id, gallery = true) })
            add(getString(R.string.save_as_file) to {
                exportPhoto = photo.id
                when (photo.format) {
                    PhotoFormat.JPEG -> jpegDocument.launch(photo.exportName(this@MainActivity))
                    PhotoFormat.PNG -> pngDocument.launch(photo.exportName(this@MainActivity))
                }
            })
            add(getString(R.string.export_as_video) to {
                chooseTrack(getString(R.string.select_video_track), photo.tracks) { track ->
                    createVideoDocument(photo, track.id)
                }
            })
            add(getString(R.string.export_as_phonograph_file) to {
                exportPhoto = photo.id
                phonographDocument.launch(photo.exportName(this@MainActivity, "pph"))
            })
            add(getString(R.string.share_phonograph_photo) to { model.share(photo.id) })
        }
        showActions(if (photo.hasPendingTranscription) getString(R.string.export_current_version) else getString(R.string.export_phonograph_photo), options)
    }

    private fun createVideoDocument(photo: LibraryPhoto, trackId: String) {
        exportPhoto = photo.id
        exportTrack = trackId
        videoDocument.launch(photo.exportName(this, "mp4"))
    }

    private fun saveDocument(uri: Uri?) {
        val id = exportPhoto
        val trackId = exportTrack
        exportPhoto = null
        exportTrack = null
        if (uri != null && id != null) {
            if (trackId == null) model.export(id, uri)
            else model.exportVideo(id, trackId, uri)
        }
    }

    internal fun requestCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) launchCamera()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun launchCamera() {
        when (model.cameraMode) {
            CameraMode.IN_APP -> launchInAppCamera()
            CameraMode.SYSTEM -> launchSystemCamera()
        }
    }

    private fun launchInAppCamera() = camera.launch(Intent(this, CameraActivity::class.java))

    private fun launchSystemCamera() {
        if (systemCapture != null) return
        val file = try {
            photoCache.systemCaptureFile()
        } catch (_: IOException) {
            model.message(getString(R.string.camera_storage_full))
            return
        }
        systemCapture = file
        val uri = FileProvider.getUriForFile(this, packageName + ".files", file)
        try {
            systemCamera.launch(uri)
        } catch (_: ActivityNotFoundException) {
            handleSystemCameraUnavailable(file)
        } catch (_: SecurityException) {
            handleSystemCameraUnavailable(file)
        }
    }

    private fun handleSystemCameraUnavailable(file: File) {
        systemCapture = null
        photoCache.discard(file)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.system_camera_unavailable)
            .setPositiveButton(R.string.camera_mode_in_app) { _, _ -> launchInAppCamera() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    internal fun shareChoices(photos: List<LibraryPhoto>) {
        if (photos.isEmpty()) return
        showActions(getString(R.string.share_options), listOf(
            getString(R.string.share_video_to_wechat) to {
                chooseWeChatPhoto(photos) { photo ->
                    chooseTrack(getString(R.string.select_video_track), photo.tracks) { track ->
                        model.shareVideoToWeChat(photo.id, track.id)
                    }
                }
            },
            getString(R.string.share_phonograph_to_wechat) to { chooseWeChatPhoto(photos) { model.sharePhonographToWeChat(it.id) } },
            getString(R.string.nearby_share) to {
                nav.navigate(R.id.nearbyShareFragment, bundleOf(NearbyShareFragment.IDS to photos.map { it.id }.toTypedArray()))
            },
        ))
    }

    private fun chooseWeChatPhoto(photos: List<LibraryPhoto>, share: (LibraryPhoto) -> Unit) {
        val recordings = photos.filter(LibraryPhoto::hasAudio)
        when (recordings.size) {
            0 -> model.message(getString(R.string.record_before_export))
            1 -> share(recordings.single())
            else -> showActions(getString(R.string.select_photo_to_share), recordings.map { photo ->
                photo.name to { share(photo) }
            }, singleLine = true)
        }
    }

    private fun openIncoming(intent: Intent) {
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            else -> null
        }
        if (uri?.scheme != ContentResolver.SCHEME_CONTENT) return
        val mime = intent.type
        if (mime == APK_MIME) return
        val viewing = intent.action == Intent.ACTION_VIEW
        val requireContainer = mime == PhotoContainer.DOCUMENT_MIME ||
            (viewing && mime != null && mime != "*/*" && !mime.startsWith("image/"))
        lifecycleScope.launch {
            // Some file managers hand off an update APK as a generic VIEW attachment.
            if (viewing && withContext(Dispatchers.IO) { contentResolver.isPackageArchive(uri) }) return@launch
            model.open(uri, requireContainer = requireContainer)
        }
    }

    private fun confirmStaticCopy(name: String) {
        staticCopyDialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.create_static_photo))
            .setMessage(getString(R.string.static_photo_explanation, name))
            .setPositiveButton(getString(R.string.create_copy)) { _, _ -> model.resolveStaticCopy(true) }
            .setNegativeButton(getString(R.string.cancel)) { _, _ -> model.resolveStaticCopy(false) }
            .setOnCancelListener { model.resolveStaticCopy(false) }
            .show().apply { setOnDismissListener { staticCopyDialog = null } }
    }

    private fun share(event: EditorViewModel.Event.Share) {
        val uri = FileProvider.getUriForFile(this, packageName + ".files", event.file)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = if (event.toWeChat && event.mime == PhotoContainer.DOCUMENT_MIME) "application/octet-stream" else event.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(contentResolver, event.file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(share, getString(R.string.share_phonograph_photo))
        if (event.toWeChat) {
            try {
                startActivity(Intent(share).setPackage("com.tencent.mm"))
                return
            } catch (_: ActivityNotFoundException) {
                // The installed version may not have a receiver for this MIME type.
            } catch (_: SecurityException) {
                // Let Android present other available share targets.
            }
            MaterialAlertDialogBuilder(this)
                .setMessage(R.string.share_wechat_unavailable)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.share_with_system) { _, _ -> startActivity(chooser) }
                .show()
        } else {
            startActivity(chooser)
        }
    }

    override fun onStop() {
        if (!isChangingConfigurations) model.stopRecording()
        super.onStop()
    }

    override fun onDestroy() {
        staticCopyDialog?.dismiss()
        if (isFinishing) systemCapture?.let(photoCache::discard)
        super.onDestroy()
    }
}

private const val APK_MIME = "application/vnd.android.package-archive"

private fun ContentResolver.isPackageArchive(uri: Uri): Boolean {
    if (uri.lastPathSegment?.endsWith(".apk", ignoreCase = true) == true) return true
    if (runCatching { getType(uri) }.getOrNull() == APK_MIME) return true
    val name = runCatching {
        query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()
    return name?.endsWith(".apk", ignoreCase = true) == true
}

private object PhotoFragmentFactory : FragmentFactory() {
    // Saved fragment state can still use the class names from earlier app versions.
    private val previousNames = mapOf(
        "com.photophonograph.app.LibraryFragment" to LibraryFragment::class.java.name,
        "com.photophonograph.app.SettingsFragment" to SettingsFragment::class.java.name,
        "com.photophonograph.app.AboutFragment" to AboutFragment::class.java.name,
        "com.photophonograph.app.PhotoViewerFragment" to PhotoViewerFragment::class.java.name,
    )

    override fun instantiate(classLoader: ClassLoader, className: String) =
        super.instantiate(classLoader, previousNames[className] ?: className)
}
