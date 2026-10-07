package com.motovoice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.motovoice.mesh.MeshPrerequisites
import com.motovoice.ui.MotoVoiceApp
import com.motovoice.ui.MotoVoiceViewModel

class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<MotoVoiceViewModel>()
    private val permissionsGranted = mutableStateOf(false)

    override fun onResume() {
        super.onResume()
        permissionsGranted.value = missingPermissions().isEmpty()
        viewModel.restartDiscovery()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) {
                permissionsGranted.value = missingPermissions().isEmpty()
                viewModel.restartDiscovery()
            }
            val qrScanner = rememberLauncherForActivityResult(ScanContract()) { result ->
                result.contents?.let(viewModel::joinFromQr)
            }
            val scanOptions = ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Наведи камеру на QR-код комнаты")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
            val cameraPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission(),
            ) { granted ->
                if (granted) qrScanner.launch(scanOptions)
            }
            LaunchedEffect(Unit) {
                val missing = missingPermissions()
                permissionsGranted.value = missing.isEmpty()
                if (missing.isNotEmpty()) permissionLauncher.launch(missing)
            }
            val allPermissionsGranted by permissionsGranted
            MotoVoiceApp(
                viewModel = viewModel,
                permissionsGranted = allPermissionsGranted,
                onRequestPermissions = {
                    val missing = missingPermissions()
                    if (missing.isNotEmpty()) permissionLauncher.launch(missing)
                },
                onOpenAppSettings = {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                },
                onScanQr = {
                    if (ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        qrScanner.launch(scanOptions)
                    } else {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                },
            )
        }
    }

    private fun requiredPermissions(): Array<String> =
        (MeshPrerequisites.requiredRuntimePermissions().asList() + Manifest.permission.CAMERA)
            .distinct()
            .toTypedArray()

    private fun missingPermissions(): Array<String> = requiredPermissions().filter {
        ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
    }.toTypedArray()
}
