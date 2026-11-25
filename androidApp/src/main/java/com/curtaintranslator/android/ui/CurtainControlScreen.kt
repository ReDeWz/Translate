package com.curtaintranslator.android.ui

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material.icons.filled.Check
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import com.curtaintranslator.android.ml.MlKitTranslationProvider
import com.curtaintranslator.android.service.CurtainRuntimeStatus
import com.curtaintranslator.android.service.CurtainServiceState
import com.curtaintranslator.shared.color.ContrastMath
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.SupportedLanguages
import com.curtaintranslator.shared.model.ToolbarIconsConfig
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CurtainControlScreen(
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
        HeaderRow(isRunning = status.isRunning)

        PrimaryActionCard(
            status = status,
            onStartCurtain = onStartCurtain,
            onStopCurtain = onStopCurtain,
            onCenterCurtain = onCenterCurtain,
            onForceScan = onForceScan,
        )

        PermissionsCard(
            hasOverlayPermission = hasOverlayPermission,
            hasNotificationPermission = hasNotificationPermission,
            onRequestOverlayPermission = onRequestOverlayPermission,
            onRequestNotificationPermission = onRequestNotificationPermission,
        )

        LanguageSectionCard(
            cfg = cfg,
            modelsReady = modelsReady,
            isDownloadingModels = isDownloadingModels,
            downloadError = downloadError,
            onUpdateConfig = { transform ->
                CurtainServiceState.updateConfig(transform)
                onConfigChanged()
            },
            onDownloadModels = {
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
        )

        AppearanceAndToolbarCard(
            cfg = cfg,
            onUpdateConfig = { transform ->
                CurtainServiceState.updateConfig(transform)
                onConfigChanged()
            },
        )

        BehaviorCard(
            cfg = cfg,
            onUpdateConfig = { transform ->
                CurtainServiceState.updateConfig(transform)
                onConfigChanged()
            },
        )

        SamplePlaygroundSection()

        Spacer(Modifier.height(48.dp))
    }
}

@Composable
private fun HeaderRow(isRunning: Boolean) {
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
                color = CurtainPalette.TextMuted,
            )
        }
        Box(
            modifier = Modifier
                .size(12.dp)
                .clip(CircleShape)
                .background(if (isRunning) CurtainPalette.Success else CurtainPalette.InactiveDot),
        )
    }
}

@Composable
private fun PrimaryActionCard(
    status: CurtainRuntimeStatus,
    onStartCurtain: () -> Unit,
    onStopCurtain: () -> Unit,
    onCenterCurtain: () -> Unit,
    onForceScan: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CurtainPalette.HighlightCard),
        border = BorderStroke(1.dp, CurtainPalette.AccentStrong),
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
                color = if (status.lastError != null) CurtainPalette.ErrorSoft else Color(0xFFE2E8F0),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!status.isRunning) {
                    Button(
                        onClick = onStartCurtain,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CurtainPalette.AccentStrong,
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
                            containerColor = CurtainPalette.Danger,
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
                        border = BorderStroke(1.dp, CurtainPalette.Accent),
                    ) {
                        Text("Centrar", fontSize = 12.5.sp)
                    }
                    OutlinedButton(
                        onClick = onForceScan,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, CurtainPalette.Accent),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Escanear")
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionsCard(
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
) {
    SectionCard("Permisos del sistema") {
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

@Composable
private fun LanguageSectionCard(
    cfg: CurtainConfig,
    modelsReady: Boolean?,
    isDownloadingModels: Boolean,
    downloadError: String?,
    onUpdateConfig: ((CurtainConfig) -> CurtainConfig) -> Unit,
    onDownloadModels: () -> Unit,
) {
    SectionCard("Idiomas y modelo offline (0 €)") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LanguagePicker(
                label = "Origen",
                selectedCode = cfg.sourceLang,
                modifier = Modifier.weight(1f),
                onSelect = { code -> onUpdateConfig { it.copy(sourceLang = code) } },
            )
            IconButton(
                onClick = {
                    onUpdateConfig { it.copy(sourceLang = it.targetLang, targetLang = it.sourceLang) }
                },
            ) {
                Icon(
                    Icons.Default.SwapHoriz,
                    contentDescription = "Intercambiar idiomas",
                    tint = CurtainPalette.AccentSoft,
                )
            }
            LanguagePicker(
                label = "Destino",
                selectedCode = cfg.targetLang,
                modifier = Modifier.weight(1f),
                onSelect = { code -> onUpdateConfig { it.copy(targetLang = code) } },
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
                color = if (modelsReady == true) CurtainPalette.Success else CurtainPalette.TextSecondary,
                modifier = Modifier.weight(1f),
            )
            if (isDownloadingModels) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            } else if (modelsReady != true) {
                OutlinedButton(
                    onClick = onDownloadModels,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Descargar", fontSize = 12.sp)
                }
            }
        }
        if (downloadError != null) {
            Text(downloadError, color = CurtainPalette.ErrorSoft, fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceAndToolbarCard(
    cfg: CurtainConfig,
    onUpdateConfig: ((CurtainConfig) -> CurtainConfig) -> Unit,
) {
    SectionCard("Apariencia de la línea y barra flotante") {
        LabeledSwitchRow(
            title = "Modo solo línea (ocultar barra de iconos)",
            subtitle = "Deja únicamente la línea limpia; haz doble toque sobre ella para volver a mostrar los iconos",
            checked = cfg.minimalLineOnly,
            onCheckedChange = { enabled -> onUpdateConfig { it.copy(minimalLineOnly = enabled) } },
        )

        Text("Color de la línea", fontSize = 13.sp, color = CurtainPalette.TextSecondary)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (preset in CurtainLineColors.presets) {
                val selected = cfg.lineColorArgb == preset.argb
                val swatchColor = Color(preset.argb)
                val checkTint = Color(ContrastMath.chooseContrastTextColor(preset.argb))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(swatchColor)
                        .border(
                            width = if (selected) 2.5.dp else 1.dp,
                            color = if (selected) Color.White else CurtainPalette.SubtleBorder,
                            shape = CircleShape,
                        )
                        .clickable { onUpdateConfig { it.copy(lineColorArgb = preset.argb) } },
                ) {
                    if (selected) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = preset.name,
                            tint = checkTint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        Text("Grosor de línea", fontSize = 13.sp, color = CurtainPalette.TextSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (thickness in LineThickness.entries) {
                SelectableChip(
                    label = thickness.label,
                    selected = cfg.lineThickness == thickness,
                    onClick = { onUpdateConfig { it.copy(lineThickness = thickness) } },
                )
            }
        }

        if (!cfg.minimalLineOnly) {
            Text("Iconos visibles en la barra", fontSize = 13.sp, color = CurtainPalette.TextSecondary)
            val icons = cfg.toolbarIcons
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconToggleChip("Idiomas", icons.showLanguagePicker) { v ->
                    onUpdateConfig { it.copy(toolbarIcons = icons.copy(showLanguagePicker = v)) }
                }
                IconToggleChip("Invertir ⇅", icons.showDirectionButton) { v ->
                    onUpdateConfig { it.copy(toolbarIcons = icons.copy(showDirectionButton = v)) }
                }
                IconToggleChip("Escanear ↻", icons.showScanButton) { v ->
                    onUpdateConfig { it.copy(toolbarIcons = icons.copy(showScanButton = v)) }
                }
                IconToggleChip("Auto A", icons.showAutoToggle) { v ->
                    onUpdateConfig { it.copy(toolbarIcons = icons.copy(showAutoToggle = v)) }
                }
                IconToggleChip("Solo línea —", icons.showMinimalToggle) { v ->
                    onUpdateConfig { it.copy(toolbarIcons = icons.copy(showMinimalToggle = v)) }
                }
                IconToggleChip("Cerrar ✕", icons.showCloseButton) { v ->
                    onUpdateConfig { it.copy(toolbarIcons = icons.copy(showCloseButton = v)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BehaviorCard(
    cfg: CurtainConfig,
    onUpdateConfig: ((CurtainConfig) -> CurtainConfig) -> Unit,
) {
    SectionCard("Dirección y comportamiento") {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SelectableChip(
                label = "↑ Arriba traducido",
                selected = cfg.direction == CurtainDirection.ABOVE_TRANSLATED,
                onClick = { onUpdateConfig { it.copy(direction = CurtainDirection.ABOVE_TRANSLATED) } },
            )
            SelectableChip(
                label = "↓ Abajo traducido",
                selected = cfg.direction == CurtainDirection.BELOW_TRANSLATED,
                onClick = { onUpdateConfig { it.copy(direction = CurtainDirection.BELOW_TRANSLATED) } },
            )
            SelectableChip(
                label = "▭ Banda / Lupa",
                selected = cfg.direction == CurtainDirection.BAND_ONLY,
                onClick = { onUpdateConfig { it.copy(direction = CurtainDirection.BAND_ONLY) } },
            )
        }

        LabeledSwitchRow(
            title = "Ocultar original 100% opaco",
            subtitle = "Cubre por completo el texto original (haz scroll desde la zona sin traducir o el borde derecho)",
            checked = cfg.solidOpaqueMode,
            onCheckedChange = { enabled -> onUpdateConfig { it.copy(solidOpaqueMode = enabled) } },
        )

        LabeledSwitchRow(
            title = "Auto-escaneo inteligente al hacer scroll",
            subtitle = "Limpia traducciones viejas al desplazarte y actualiza al parar",
            checked = cfg.autoScanEnabled,
            onCheckedChange = { enabled -> onUpdateConfig { it.copy(autoScanEnabled = enabled) } },
        )
    }
}

@Composable
private fun SamplePlaygroundSection() {
    Text(
        text = "Zona de prueba rápida (Obsidian / Novela en inglés)",
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        color = CurtainPalette.TextSecondary,
    )
    Text(
        text = "Activa la cortina arriba y desliza la barra sobre estas tarjetas, o minimiza la app y pruébala sobre Chrome o cualquier otra aplicación.",
        fontSize = 12.sp,
        color = CurtainPalette.TextMuted,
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
}

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CurtainPalette.CardSurface),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            content()
        }
    }
}

@Composable
private fun LabeledSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontSize = 13.5.sp)
            Text(subtitle, fontSize = 11.5.sp, color = CurtainPalette.TextMuted)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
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
                tint = if (granted) CurtainPalette.Success else CurtainPalette.Warning,
                modifier = Modifier.size(18.dp),
            )
            Text(title, fontSize = 13.5.sp)
        }
        if (!granted) {
            OutlinedButton(onClick = onAction, shape = RoundedCornerShape(10.dp)) {
                Text(actionLabel, fontSize = 12.sp)
            }
        } else {
            Text("Activo", color = CurtainPalette.Success, fontSize = 12.sp, fontWeight = FontWeight.Medium)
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
            color = CurtainPalette.InputSurface,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, CurtainPalette.SubtleBorder),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = true },
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(label, fontSize = 11.sp, color = CurtainPalette.TextMuted)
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
private fun SelectableChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontSize = 12.5.sp) },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = CurtainPalette.ChipSelected,
            selectedLabelColor = Color.White,
        ),
    )
}

@Composable
private fun IconToggleChip(label: String, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    SelectableChip(
        label = if (enabled) "✓ $label" else label,
        selected = enabled,
        onClick = { onToggle(!enabled) },
    )
}

@Composable
private fun SampleEnglishCard(title: String, body: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CurtainPalette.SampleCard),
        border = BorderStroke(1.dp, CurtainPalette.SampleBorder),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = CurtainPalette.TextPrimary)
            Text(body, fontSize = 13.5.sp, lineHeight = 20.sp, color = CurtainPalette.TextSecondary)
        }
    }
}
