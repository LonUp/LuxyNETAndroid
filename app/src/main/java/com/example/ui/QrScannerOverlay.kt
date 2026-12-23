package com.example.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.example.R
import com.example.core.QrCodeDecoder
import com.example.core.QrImageUnreadable
import com.example.core.QrPayloadRejected
import com.example.core.SubscriptionRefreshSchedule
import com.example.data.import.QrImportResult
import com.example.data.import.QrProviderConsent
import com.example.i18n.BidiText
import com.example.i18n.Digits
import com.example.i18n.UiText
import com.example.ui.theme.LocalLuxyColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal enum class QrCameraState { READY, PERMISSION_REQUIRED, UNAVAILABLE }

@Composable
internal fun QrScannerOverlay(
    enabled: Boolean,
    onClose: () -> Unit,
    onDecoded: suspend (String) -> QrImportResult,
    onConfirm: suspend (QrProviderConsent, List<String>, SubscriptionRefreshSchedule) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val locale = LocalConfiguration.current.locales[0]
    val importAllowed by rememberUpdatedState(enabled)
    var cameraAvailable by remember(context) {
        mutableStateOf(context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
    }
    var cameraGranted by remember(context) {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var requestedPermission by rememberSaveable { mutableStateOf(false) }
    var choosingPhoto by rememberSaveable { mutableStateOf(false) }
    var processing by remember { mutableStateOf(false) }
    var consent by remember { mutableStateOf<QrProviderConsent?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val missingQr = stringResource(R.string.qr_no_code)
    val unreadable = stringResource(R.string.qr_image_unreadable)
    val noPicker = stringResource(R.string.qr_no_picker)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { cameraGranted = it }

    fun requestCamera() {
        requestedPermission = true
        permission.launch(Manifest.permission.CAMERA)
    }

    fun reject(message: String) {
        error = UiText.translate(locale.language, message)
    }

    suspend fun applyDecoded(text: String) {
        if (!importAllowed) return
        when (val result = onDecoded(text)) {
            is QrProviderConsent -> if (importAllowed) consent = result else result.cancel()
            is QrImportResult.Rejected -> reject(result.message)
            is QrImportResult.Finished -> onClose()
        }
    }

    // PickVisualMedia falls back to ACTION_OPEN_DOCUMENT when the system photo picker is absent.
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        choosingPhoto = false
        if (uri == null || !importAllowed || processing || consent != null) return@rememberLauncherForActivityResult
        processing = true
        error = null
        scope.launch {
            try {
                val decoded = QrCodeDecoder().decodePhoto(context.contentResolver, uri)
                if (decoded == null) error = missingQr else applyDecoded(decoded)
            } catch (rejected: QrPayloadRejected) {
                reject(rejected.reason)
            } catch (_: QrImageUnreadable) {
                error = unreadable
            } finally {
                processing = false
            }
        }
    }

    LaunchedEffect(enabled, cameraAvailable) {
        if (enabled && cameraAvailable && !cameraGranted && !requestedPermission) requestCamera()
        if (!enabled) consent = null
    }
    BackHandler { if (!processing) onClose() }

    val cameraState = when {
        !cameraAvailable -> QrCameraState.UNAVAILABLE
        !cameraGranted -> QrCameraState.PERMISSION_REQUIRED
        else -> QrCameraState.READY
    }
    QrScannerContent(
        enabled = enabled,
        busy = choosingPhoto || processing,
        cameraState = cameraState,
        error = error,
        onClose = onClose,
        onAllowCamera = ::requestCamera,
        onPickPhoto = {
            choosingPhoto = true
            try {
                photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            } catch (_: ActivityNotFoundException) {
                choosingPhoto = false
                error = noPicker
            }
        },
        onRetryScan = { error = null }
    ) {
        if (consent == null) QrCameraPreview(
            onText = { text ->
                if (importAllowed && !choosingPhoto && !processing && consent == null && error == null) {
                    processing = true
                    scope.launch {
                        try {
                            applyDecoded(text)
                        } finally {
                            processing = false
                        }
                    }
                }
            },
            onRejected = { if (!choosingPhoto && !processing && consent == null) reject(it) },
            onUnavailable = { cameraAvailable = false }
        )
    }

    val providerConsent = consent
    DisposableEffect(providerConsent) {
        onDispose { providerConsent?.cancel() }
    }
    if (providerConsent != null && enabled) {
        QrProviderDialog(
            consent = providerConsent,
            submitting = processing,
            onDismiss = {
                providerConsent.cancel()
                consent = null
                onClose()
            },
            onConfirm = { names, schedule ->
                if (!processing) {
                    processing = true
                    scope.launch {
                        try {
                            onConfirm(providerConsent, names, schedule)
                            onClose()
                        } finally {
                            processing = false
                        }
                    }
                }
            }
        )
    }
}

@Composable
internal fun QrScannerContent(
    enabled: Boolean,
    busy: Boolean,
    cameraState: QrCameraState,
    error: String?,
    onClose: () -> Unit,
    onAllowCamera: () -> Unit,
    onPickPhoto: () -> Unit,
    onRetryScan: () -> Unit,
    preview: @Composable () -> Unit
) {
    val colors = LocalLuxyColors.current
    Scaffold(containerColor = colors.background, contentWindowInsets = WindowInsets.safeDrawing) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TextButton(onClick = onClose, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.qr_close))
            }
            Text(stringResource(R.string.qr_scan_title), style = MaterialTheme.typography.headlineSmall)
            when {
                !enabled -> Text(stringResource(R.string.qr_disconnected_only), color = colors.error)
                busy -> CircularProgressIndicator(Modifier.size(24.dp), color = colors.primary)
                cameraState == QrCameraState.PERMISSION_REQUIRED -> {
                    Text(stringResource(R.string.qr_permission_denied))
                    TextButton(onClick = onAllowCamera, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.qr_allow_camera))
                    }
                }
                cameraState == QrCameraState.UNAVAILABLE -> Text(stringResource(R.string.qr_no_camera))
                error == null -> preview()
            }
            if (error != null && enabled && !busy) {
                Text(error, color = colors.error)
                if (cameraState == QrCameraState.READY) {
                    TextButton(onClick = onRetryScan, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.qr_scan_again))
                    }
                }
            }
            Button(
                onClick = onPickPhoto, enabled = enabled && !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                Text(stringResource(R.string.qr_choose_photo))
            }
        }
    }
}

@Composable
internal fun QrProviderDialog(
    consent: QrProviderConsent,
    submitting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (List<String>, SubscriptionRefreshSchedule) -> Unit
) {
    val colors = LocalLuxyColors.current
    val locale = LocalConfiguration.current.locales[0]
    var names by remember(consent) { mutableStateOf(List(consent.hosts.size) { "" }) }
    var schedule by remember(consent) { mutableStateOf(SubscriptionRefreshSchedule.DEFAULT) }
    fun count(value: Int) = Digits.localize(value.toString(), locale.language)
    Dialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !submitting,
            dismissOnClickOutside = !submitting
        )
    ) {
        Box(
            Modifier.fillMaxWidth().imePadding().padding(horizontal = 24.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = colors.surface
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.qr_provider_title), style = MaterialTheme.typography.titleLarge)
                    Column(
                        Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(stringResource(R.string.qr_provider_summary, count(consent.hosts.size)))
                        if (consent.directServerCount > 0) Text(
                            stringResource(R.string.qr_provider_nodes, count(consent.directServerCount))
                        )
                        if (consent.rejectedCount > 0) Text(
                            stringResource(R.string.qr_provider_rejected, count(consent.rejectedCount))
                        )
                        consent.hosts.forEachIndexed { index, host ->
                            Column(
                                Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(BidiText.isolateLtr(host, locale), style = MaterialTheme.typography.titleSmall)
                                OutlinedTextField(
                                    value = names[index],
                                    onValueChange = { name ->
                                        names = names.toMutableList().apply { set(index, name.take(120)) }
                                    },
                                    label = { Text(stringResource(R.string.sub_name_optional)) },
                                    singleLine = true,
                                    enabled = !submitting,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        RefreshSchedulePicker(schedule, !submitting) { schedule = it }
                        if (submitting) Text(stringResource(R.string.sub_busy))
                    }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                    ) {
                        TextButton(onClick = onDismiss, enabled = !submitting, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.sub_cancel))
                        }
                        TextButton(
                            onClick = { onConfirm(names, schedule) },
                            enabled = !submitting,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text(stringResource(R.string.qr_fetch_confirm))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QrCameraPreview(
    onText: (String) -> Unit,
    onRejected: (String) -> Unit,
    onUnavailable: () -> Unit
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val colors = LocalLuxyColors.current
    val accept by rememberUpdatedState(onText)
    val reject by rememberUpdatedState(onRejected)
    val unavailable by rememberUpdatedState(onUnavailable)
    val view = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    var camera by remember { mutableStateOf<Camera?>(null) }
    LaunchedEffect(view, owner) {
        try {
            val provider = ProcessCameraProvider.awaitInstance(context)
            val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA
            else CameraSelector.DEFAULT_FRONT_CAMERA
            if (!provider.hasCamera(selector)) {
                unavailable()
                return@LaunchedEffect
            }
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val preview = Preview.Builder().build().apply { surfaceProvider = view.surfaceProvider }
                val resolution = ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                ).build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolution)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                val executor = Executors.newSingleThreadExecutor()
                val main = ContextCompat.getMainExecutor(context)
                val decoder = QrCodeDecoder()
                val open = AtomicBoolean(true)
                var delivered = false // only the analyzer executor reads or writes these two variables
                var lastFrameNs: Long? = null
                try {
                    analysis.setAnalyzer(executor) { frame ->
                        frame.use {
                            val timestamp = it.imageInfo.timestamp
                            if (!open.get() || delivered || lastFrameNs?.let { last ->
                                    timestamp - last in 0L until MIN_SCAN_INTERVAL_NS
                                } == true
                            ) return@setAnalyzer
                            lastFrameNs = timestamp
                            val y = it.planes.firstOrNull() ?: return@setAnalyzer
                            val text = try {
                                decoder.decodeLuminance(y.buffer, it.cropRect, y.rowStride, y.pixelStride)
                            } catch (invalid: QrPayloadRejected) {
                                delivered = true
                                main.execute { if (open.get()) reject(invalid.reason) }
                                return@setAnalyzer
                            }
                            if (text != null) {
                                delivered = true
                                main.execute { if (open.get()) accept(text) }
                            }
                        }
                    }
                    camera = provider.bindToLifecycle(owner, selector, preview, analysis)
                    awaitCancellation()
                } finally {
                    open.set(false)
                    try {
                        analysis.clearAnalyzer()
                        provider.unbind(preview, analysis)
                    } finally {
                        executor.shutdown()
                        camera = null
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable()
        }
    }

    Text(stringResource(R.string.qr_frame_hint), style = MaterialTheme.typography.bodyMedium)
    Box(Modifier.fillMaxWidth().height(240.dp).clip(RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        Box(Modifier.size(170.dp).border(2.dp, colors.primary, RoundedCornerShape(16.dp)))
    }
    val bound = camera
    if (bound != null && bound.cameraInfo.hasFlashUnit()) {
        var torchOn by remember(bound) { mutableStateOf(false) }
        DisposableEffect(bound, owner) {
            val observer = Observer<Int> { torchOn = it == TorchState.ON }
            bound.cameraInfo.torchState.observe(owner, observer)
            onDispose { bound.cameraInfo.torchState.removeObserver(observer) }
        }
        TextButton(
            onClick = { bound.cameraControl.enableTorch(!torchOn) },
            modifier = Modifier.heightIn(min = 48.dp)
        ) {
            Text(stringResource(if (torchOn) R.string.qr_torch_off else R.string.qr_torch_on))
        }
    }
}

private const val MIN_SCAN_INTERVAL_NS = 90_000_000L
