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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.curtaintranslator.android.ml.MlKitTranslationProvider
import com.curtaintranslator.android.service.CurtainOverlayService
import com.curtaintranslator.android.service.CurtainRuntimeStatus
import com.curtaintranslator.android.service.CurtainServiceState
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.SupportedLanguages
import kotlinx.coroutines.launch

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
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF8B5CF6),
                    secondary = Color(0xFF38BDF8),
                    background = Color(0xFF11131C),
                    surface = Color(0xFF1A1D2B),
                    onBackground = Color(0xFFF3F4F6),
                    onSurface = Color(0xFFF3F4F6),
                ),
            ) {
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
                        onStopCurtain = ::stopCurtainService,
                        onForceScan = ::forceScan,
                        onCenterCurtain = ::centerCurtain,
                        onConfigChanged = ::notifyServiceConfigChanged,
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
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        startActivity(intent)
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

    private fun stopCurtainService() {
        val intent = Intent(this, CurtainOverlayService::class.java).apply {
            action = CurtainOverlayService.ACTION_STOP
        }
        startService(intent)
    }

    private fun forceScan() {
        val intent = Intent(this, CurtainOverlayService::class.java).apply {
            action = CurtainOverlayService.ACTION_FORCE_SCAN
        }
        startService(intent)
    }

    private fun centerCurtain() {
        val intent = Intent(this, CurtainOverlayService::class.java).apply {
            action = CurtainOverlayService.ACTION_CENTER_CURTAIN
        }
        startService(intent)
    }

    private fun notifyServiceConfigChanged() {
        if (!CurtainServiceState.state.value.isRunning) return
        val intent = Intent(this, CurtainOverlayService::class.java).apply {
            action = CurtainOverlayService.ACTION_UPDATE_CONFIG
        }
        startService(intent)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CurtainControlScreen(
    status: CurtainRuntimeStatus,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    modelChecker: MlKitTranslationProvider,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onStartCurtain: () -> Unit,
    onStopCurtain: () -> Unit,
    onForceScan: () -> Unit,
    onCenterCurtain: () -> Unit,
    onConfigChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val cfg = status.config
    var modelsReady by remember { mutableStateOf<Boolean?>(null) }
    var isDownloadingModels by remember { mutableStateOf(false) }
    var downloadError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cfg.sourceLang, cfg.targetLang) {
        modelsReady = null
        downloadError = null
        val srcOk = runCatching { modelChecker.isModelDownloaded(cfg.sourceLang) }.getOrDefault(false)
        val dstOk = runCatching { modelChecker.isModelDownloaded(cfg.targetLang) }.getOrDefault(false)
        modelsReady = srcOk && dstOk
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "Curtain Translator",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
                Text(
                    text = "Cortina traductora en tiempo real • Offline ML Kit",
                    fontSize = 12.5.sp,
                    color = Color(0xFF94A3B8),
                )
            }
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(if (status.isRunning) Color(0xFF4ADE80) else Color(0xFF64748B)),
            )
        }

        // Primary Action Banner
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1B36)),
            border = BorderStroke(1.dp, Color(0xFF7C3AED)),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = status.statusMessage,
                    fontSize = 13.5.sp,
                    color = if (status.lastError != null) Color(0xFFFCA5A5) else Color(0xFFE2E8F0),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (!status.isRunning) {
                        Button(
                            onClick = onStartCurtain,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF7C3AED),
                                contentColor = Color.White,
                            ),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Activar Cortina", fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        Button(
                            onClick = onStopCurtain,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFDC2626),
                                contentColor = Color.White,
                            ),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Detener", fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(
                            onClick = onCenterCurtain,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color(0xFF8B5CF6)),
                        ) {
                            Text("Centrar", fontSize = 12.5.sp)
                        }
                        OutlinedButton(
                            onClick = onForceScan,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color(0xFF8B5CF6)),
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Escanear")
                        }
                    }
                }
            }
        }

        // Permissions Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1D2B)),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Permisos del sistema", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                PermissionRow(
                    title = "Superponer sobre otras apps",
                    granted = hasOverlayPermission,
                    actionLabel = "Habilitar",
                    onAction = onRequestOverlayPermission,
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    PermissionRow(
                        title = "Notificación de servicio activo",
                        granted = hasNotificationPermission,
                        actionLabel = "Permitir",
                        onAction = onRequestNotificationPermission,
                    )
                }
            }
        }

        // Languages & Offline Model Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1D2B)),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Idiomas y modelo offline (0 €)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LanguagePicker(
                        label = "Origen",
                        selectedCode = cfg.sourceLang,
                        modifier = Modifier.weight(1f),
                        onSelect = { code ->
                            CurtainServiceState.updateConfig { it.copy(sourceLang = code) }
                            onConfigChanged()
                        },
                    )
                    IconButton(
                        onClick = {
                            CurtainServiceState.updateConfig {
                                it.copy(sourceLang = it.targetLang, targetLang = it.sourceLang)
                            }
                            onConfigChanged()
                        },
                    ) {
                        Icon(
                            Icons.Default.SwapHoriz,
                            contentDescription = "Intercambiar idiomas",
                            tint = Color(0xFFA78BFA),
                        )
                    }
                    LanguagePicker(
                        label = "Destino",
                        selectedCode = cfg.targetLang,
                        modifier = Modifier.weight(1f),
                        onSelect = { code ->
                            CurtainServiceState.updateConfig { it.copy(targetLang = code) }
                            onConfigChanged()
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = when {
                            isDownloadingModels -> "Descargando paquete offline (~30 MB)..."
                            modelsReady == true -> "Paquete offline listo en el dispositivo"
                            modelsReady == false -> "Paquete offline pendiente de descarga"
                            else -> "Comprobando paquetes offline..."
                        },
                        fontSize = 12.5.sp,
                        color = if (modelsReady == true) Color(0xFF4ADE80) else Color(0xFFCBD5E1),
                        modifier = Modifier.weight(1f),
                    )
                    if (isDownloadingModels) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    } else if (modelsReady != true) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    isDownloadingModels = true
                                    downloadError = null
                                    val res = modelChecker.ensureModelsDownloaded(cfg.sourceLang, cfg.targetLang)
                                    isDownloadingModels = false
                                    if (res.isSuccess) {
                                        modelsReady = true
                                    } else {
                                        downloadError = res.exceptionOrNull()?.message ?: "Error descargando modelo"
                                    }
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Descargar", fontSize = 12.sp)
                        }
                    }
                }
                if (downloadError != null) {
                    Text(downloadError!!, color = Color(0xFFFCA5A5), fontSize = 12.sp)
                }
            }
        }

        // Curtain Behavior Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1D2B)),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Dirección de la cortina", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DirectionChip(
                        label = "↑ Arriba traducido",
                        selected = cfg.direction == CurtainDirection.ABOVE_TRANSLATED,
                        onClick = {
                            CurtainServiceState.setDirection(CurtainDirection.ABOVE_TRANSLATED)
                            onConfigChanged()
                        },
                    )
                    DirectionChip(
                        label = "↓ Abajo traducido",
                        selected = cfg.direction == CurtainDirection.BELOW_TRANSLATED,
                        onClick = {
                            CurtainServiceState.setDirection(CurtainDirection.BELOW_TRANSLATED)
                            onConfigChanged()
                        },
                    )
                    DirectionChip(
                        label = "▭ Banda / Lupa",
                        selected = cfg.direction == CurtainDirection.BAND_ONLY,
                        onClick = {
                            CurtainServiceState.setDirection(CurtainDirection.BAND_ONLY)
                            onConfigChanged()
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Ocultar original 100% opaco", fontSize = 13.5.sp)
                        Text(
                            "Cubre por completo el texto original (haz scroll desde la zona sin traducir o el borde derecho)",
                            fontSize = 11.5.sp,
                            color = Color(0xFF94A3B8),
                        )
                    }
                    Switch(
                        checked = cfg.solidOpaqueMode,
                        onCheckedChange = { enabled ->
                            CurtainServiceState.updateConfig { it.copy(solidOpaqueMode = enabled) }
                            onConfigChanged()
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-escaneo inteligente al hacer scroll", fontSize = 13.5.sp)
                        Text(
                            "Oculta traducciones viejas al desplazarte y actualiza al parar",
                            fontSize = 11.5.sp,
                            color = Color(0xFF94A3B8),
                        )
                    }
                    Switch(
                        checked = cfg.autoScanEnabled,
                        onCheckedChange = { enabled ->
                            CurtainServiceState.updateConfig { it.copy(autoScanEnabled = enabled) }
                            onConfigChanged()
                        },
                    )
                }
            }
        }

        // Built-in Obsidian-style English Test Playground (for instant testing right after activating!)
        Text(
            text = "Zona de prueba rápida (Obsidian / Novela en inglés)",
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp,
            color = Color(0xFFCBD5E1),
        )
        Text(
            text = "Activa la cortina arriba y desliza la barra sobre estas tarjetas, o minimiza la app y pruébala sobre Chrome o cualquier otra aplicación.",
            fontSize = 12.sp,
            color = Color(0xFF94A3B8),
        )

        SampleEnglishCard(
            title = "Smart Connections",
            body = "Find related notes and excerpts while writing. Your AI link building assistant helps you discover forgotten ideas inside your vault.",
        )
        SampleEnglishCard(
            title = "Extended Graph",
            body = "Extends the features of the core Graph view, display images, manage folders, and explore deep knowledge connections effortlessly.",
        )
        SampleEnglishCard(
            title = "Chapter 1 — The Glass Curtain",
            body = "Rain tapped softly against the narrow window as Elena opened the weathered notebook. Every page held sentences in a language she was only beginning to understand.",
        )

        Spacer(Modifier.height(48.dp))
    }
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint = if (granted) Color(0xFF4ADE80) else Color(0xFFFBBF24),
                modifier = Modifier.size(18.dp),
            )
            Text(title, fontSize = 13.5.sp)
        }
        if (!granted) {
            OutlinedButton(
                onClick = onAction,
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(actionLabel, fontSize = 12.sp)
            }
        } else {
            Text("Activo", color = Color(0xFF4ADE80), fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun LanguagePicker(
    label: String,
    selectedCode: String,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Surface(
            color = Color(0xFF25293C),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, Color(0xFF334155)),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = true },
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(label, fontSize = 11.sp, color = Color(0xFF94A3B8))
                Text(
                    text = SupportedLanguages.displayNameFor(selectedCode),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (lang in SupportedLanguages.all) {
                DropdownMenuItem(
                    text = { Text("${lang.displayName} (${lang.code.uppercase()})") },
                    onClick = {
                        expanded = false
                        onSelect(lang.code)
                    },
                )
            }
        }
    }
}

@Composable
private fun DirectionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontSize = 12.5.sp) },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = Color(0xFF5B21B6),
            selectedLabelColor = Color.White,
        ),
    )
}

@Composable
private fun SampleEnglishCard(title: String, body: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E)),
        border = BorderStroke(1.dp, Color(0xFF2E2E38)),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color(0xFFF8FAFC))
            Text(body, fontSize = 13.5.sp, lineHeight = 20.sp, color = Color(0xFFCBD5E1))
        }
    }
}
