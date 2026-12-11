package com.amyrmo.damavand.lite.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.amyrmo.damavand.lite.AppNotificationManager
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.RulesetImporter
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage

/**
 * QR scan import (3.2.0, PattNG): point the camera at a config QR code
 * (or a subscription QR). The scanned text goes through the same
 * add-subscription path as a pasted link, so single links and sub URLs
 * both work. One scan at a time — after a scan the screen closes.
 *
 * Wave B (item 4): a ruleset QR is routed to the ruleset import
 * instead — raw ruleset JSON in the code, or a .json URL (see
 * RulesetImporter.looksLikeRuleset).
 */

@Composable
fun ScannerScreen(vm: LiteViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }
    // The analyzer closure reads this State object (stable reference),
    // so the one-scan guard stays correct across recompositions.
    val scanned = remember { mutableStateOf<String?>(null) }
    // The last code that failed to import: ignored for the rest of
    // this visit, so a bad QR held in view doesn't loop (a toast,
    // and for a sub URL a new fetch, on every frame).
    val lastFailed = remember { mutableStateOf<String?>(null) }
    // Camera + ML Kit live only as long as this screen: the provider is
    // bound to the Activity's lifecycle, so release it on dispose
    // (otherwise the camera stays on until the activity stops).
    val providerFuture = remember { ProcessCameraProvider.getInstance(context) }
    val scanner = remember { BarcodeScanning.getClient() }
    val disposed = remember { booleanArrayOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            disposed[0] = true
            providerFuture.addListener({
                runCatching { providerFuture.get().unbindAll() }
            }, ContextCompat.getMainExecutor(context))
            scanner.close()
        }
    }
    val subImport by vm.subImport.collectAsState()
    // Wave B (item 4): the ruleset import's outcome, for QR scans
    // that carried a ruleset instead of a subscription.
    val rulesetImport by vm.rulesetImport.collectAsState()

    LaunchedEffect(Unit) {
        if (!hasPermission) permissionLauncher.launch(Manifest.permission.CAMERA)
    }
    LaunchedEffect(subImport) {
        when (val st = subImport) {
            is LiteViewModel.SubImportState.Added -> {
                vm.resetSubImport()
                // 1.0.20 (audit UI): the toast carried no name or
                // count — same toast as the Servers tab's add dialog.
                AppNotificationManager.show(
                    if (st.single) {
                        context.getString(R.string.subs_imported_single, st.count)
                    } else {
                        context.getString(R.string.subs_imported, st.name, st.count)
                    }
                )
                onBack()
            }
            // 1.0.11 (§8): the scanned sub was saved first and the
            // fetch failed on the network — the empty sub stays, so
            // the scan still counts as done.
            is LiteViewModel.SubImportState.SavedUnreachable -> {
                vm.resetSubImport()
                AppNotificationManager.show(
                    context.getString(R.string.subs_saved_unreachable, st.name)
                )
                onBack()
            }
            is LiteViewModel.SubImportState.Failed -> {
                vm.resetSubImport()
                // 1.0.20 (audit UI): the string needs %1$d when a
                // count rides with the failure (HTTP status,
                // unsupported count) — getString(resId) with no
                // argument crashed with MissingFormatArgumentException.
                AppNotificationManager.show(
                    if (st.count > 0) context.getString(st.resId, st.count)
                    else context.getString(st.resId)
                )
                // 1.0.20 (audit UI): a bad QR held in view re-fetched
                // and re-toasted forever — the 4 s cooldown only
                // delayed the loop. A failed code stays blocked until
                // the screen is left (a different code still scans).
                lastFailed.value = scanned.value
                scanned.value = null
            }
            else -> Unit
        }
    }
    LaunchedEffect(rulesetImport) {
        when (val st = rulesetImport) {
            is LiteViewModel.RulesetImportState.Imported -> {
                vm.resetRulesetImport()
                val r = st.result
                var msg = if (r.profileTargets > 0) {
                    context.getString(R.string.routing_ruleset_imported_targets, r.added, r.profileTargets)
                } else {
                    context.getString(R.string.routing_ruleset_imported, r.added)
                }
                if (r.unknownTargets > 0) {
                    msg += " — " + context.getString(R.string.routing_ruleset_imported_unknown, r.unknownTargets)
                }
                if (r.dropped > 0) {
                    msg += " — " + context.getString(R.string.routing_ruleset_imported_dropped, r.dropped)
                }
                AppNotificationManager.show(msg)
                onBack()
            }
            is LiteViewModel.RulesetImportState.Failed -> {
                vm.resetRulesetImport()
                AppNotificationManager.show(
                    context.getString(R.string.routing_ruleset_failed)
                )
                // Same bad-code guard as the sub path: a failed code
                // stays blocked until the screen is left.
                lastFailed.value = scanned.value
                scanned.value = null
            }
            is LiteViewModel.RulesetImportState.Empty -> {
                vm.resetRulesetImport()
                AppNotificationManager.show(
                    context.getString(R.string.routing_ruleset_empty)
                )
                lastFailed.value = scanned.value
                scanned.value = null
            }
            else -> Unit
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        SubScreenHeader(titleRes = R.string.qr_scan_title, onBack = onBack)
        Spacer(Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.qr_scan_hint),
            fontSize = 14.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(16.dp))
        if (!hasPermission) {
            // 1.0.20 (audit UI): a denial used to leave only static
            // text — offer to ask again, and to open the app's
            // settings where the permission can be turned on.
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
            ) {
                Text(
                    text = stringResource(R.string.qr_need_permission),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(16.dp))
                androidx.compose.material3.Button(
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }
                ) {
                    Text(
                        text = stringResource(R.string.qr_permission_retry),
                        fontFamily = Vazirmatn
                    )
                }
                Spacer(Modifier.height(8.dp))
                androidx.compose.material3.TextButton(
                    onClick = {
                        val intent = Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", context.packageName, null)
                        )
                        context.startActivity(intent)
                    }
                ) {
                    Text(
                        text = stringResource(R.string.qr_permission_settings),
                        fontFamily = Vazirmatn
                    )
                }
            }
        } else {
            AndroidView(
                factory = { ctx ->
                    val previewView = PreviewView(ctx)
                    providerFuture.addListener({
                        // Left the screen before the provider was ready.
                        if (disposed[0]) return@addListener
                        // 1.0.7 (U-17): get() was outside any try — a
                        // failed CameraProvider creation crashed on the
                        // main thread. Leave the screen's empty state
                        // instead.
                        val provider = try {
                            providerFuture.get()
                        } catch (e: Exception) {
                            if (e is InterruptedException) Thread.currentThread().interrupt()
                            return@addListener
                        }
                        val preview = Preview.Builder().build().also {
                            it.setSurfaceProvider(previewView.surfaceProvider)
                        }
                        val analyzer = ImageAnalysis.Builder()
                            .setBackpressureStrategy(
                                ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                            )
                            .build()
                        analyzer.setAnalyzer(
                            ContextCompat.getMainExecutor(ctx)
                        ) { imageProxy ->
                            if (disposed[0]) {
                                imageProxy.close()
                                return@setAnalyzer
                            }
                            val mediaImage = imageProxy.image
                            if (mediaImage == null) {
                                imageProxy.close()
                                return@setAnalyzer
                            }
                            val image = InputImage.fromMediaImage(
                                mediaImage, imageProxy.imageInfo.rotationDegrees
                            )
                            scanner.process(image)
                                .addOnSuccessListener { barcodes ->
                                    val value = barcodes
                                        .firstOrNull()?.rawValue?.trim()
                                    val alreadyFailed = value == lastFailed.value
                                    if (!value.isNullOrEmpty() && scanned.value == null && !alreadyFailed) {
                                        scanned.value = value
                                        // Wave B (item 4): a ruleset QR —
                                        // raw JSON, or a .json URL — goes
                                        // to the ruleset import, not to
                                        // add-subscription.
                                        if (RulesetImporter.looksLikeRuleset(value)) {
                                            if (value.trim().startsWith("[")) {
                                                vm.importRulesetText(value)
                                            } else {
                                                vm.importRulesetFromUrl(value) {}
                                            }
                                        } else {
                                            vm.addSubscription(value)
                                        }
                                    }
                                }
                                .addOnCompleteListener { imageProxy.close() }
                        }
                        val owner = ctx as? LifecycleOwner ?: return@addListener
                        try {
                            provider.unbindAll()
                            provider.bindToLifecycle(
                                owner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analyzer
                            )
                        } catch (_: Exception) {
                        }
                    }, ContextCompat.getMainExecutor(ctx))
                    previewView
                },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 24.dp)
            )
        }
    }
}
