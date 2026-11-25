package com.curtaintranslator.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.curtaintranslator.android.ml.MlKitTranslationProvider
import com.curtaintranslator.android.service.CurtainOverlayService
import com.curtaintranslator.android.service.CurtainServiceState
import com.curtaintranslator.android.ui.CurtainControlScreen
import com.curtaintranslator.android.ui.CurtainTranslatorTheme

class MainActivity : ComponentActivity() {

    private val modelChecker = MlKitTranslationProvider()
    private var hasOverlayPermission by mutableStateOf(false)
    private var hasNotificationPermission by mutableStateOf(true)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasNotificationPermission = granted
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(this, CurtainOverlayService::class.java).apply {
                action = CurtainOverlayService.ACTION_START
                putExtra(CurtainOverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(CurtainOverlayService.EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            CurtainServiceState.setError("Permiso de captura de pantalla cancelado.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshPermissions()

        setContent {
            val runtimeState by CurtainServiceState.state.collectAsStateWithLifecycle()
            CurtainTranslatorTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    CurtainControlScreen(
                        status = runtimeState,
                        hasOverlayPermission = hasOverlayPermission,
                        hasNotificationPermission = hasNotificationPermission,
                        modelChecker = modelChecker,
                        onRequestOverlayPermission = ::openOverlaySettings,
                        onRequestNotificationPermission = ::requestNotificationPermission,
                        onStartCurtain = ::requestScreenCaptureAndStart,
                        onStopCurtain = { sendServiceAction(CurtainOverlayService.ACTION_STOP) },
                        onForceScan = { sendServiceAction(CurtainOverlayService.ACTION_FORCE_SCAN) },
                        onCenterCurtain = { sendServiceAction(CurtainOverlayService.ACTION_CENTER_CURTAIN) },
                        onConfigChanged = {
                            if (CurtainServiceState.state.value.isRunning) {
                                sendServiceAction(CurtainOverlayService.ACTION_UPDATE_CONFIG)
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    override fun onDestroy() {
        modelChecker.close()
        super.onDestroy()
    }

    private fun refreshPermissions() {
        hasOverlayPermission = Settings.canDrawOverlays(this)
        hasNotificationPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun openOverlaySettings() {
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
        )
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestScreenCaptureAndStart() {
        refreshPermissions()
        if (!hasOverlayPermission) {
            openOverlaySettings()
            return
        }
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionManager.createScreenCaptureIntent(
                MediaProjectionConfig.createConfigForDefaultDisplay(),
            )
        } else {
            projectionManager.createScreenCaptureIntent()
        }
        mediaProjectionLauncher.launch(intent)
    }

    private fun sendServiceAction(action: String) {
        startService(Intent(this, CurtainOverlayService::class.java).apply { this.action = action })
    }
}
