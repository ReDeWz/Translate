package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.capture.OcrHelperHealth
import com.curtaintranslator.desktop.service.TranslationQueue
import com.curtaintranslator.desktop.telemetry.BusyComponent
import com.curtaintranslator.desktop.telemetry.ErrorFields
import com.curtaintranslator.desktop.telemetry.LogLevel
import com.curtaintranslator.desktop.telemetry.SeriesStats
import com.curtaintranslator.desktop.telemetry.StallWatchdog
import com.curtaintranslator.desktop.telemetry.Telemetry
import com.curtaintranslator.desktop.telemetry.TelemetrySnapshot
import com.curtaintranslator.desktop.telemetry.TelemetryTuning
import com.curtaintranslator.desktop.translation.ProviderHealth
import com.curtaintranslator.desktop.translation.TranslationEngineType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Where the debug panel reads from: plain functions, so the panel does not depend on the controller. Every
 * function but [setLevel] is called on the panel's reader thread (never the EDT), about 4 times a second while
 * the panel is visible, so each must be cheap and thread-safe. [setLevel] runs on the EDT when the user picks a
 * level. The defaults read the process-wide [Telemetry] and [StallWatchdog]; the others show "sin datos" until wired.
 */
internal data class DebugSources(
    val telemetry: () -> TelemetrySnapshot = Telemetry::snapshot,
    val recentErrors: (Int) -> List<String> = Telemetry::recentErrors,
    val writerAlive: () -> Boolean = { Telemetry.writerAlive },
    val setLevel: (LogLevel) -> Unit = Telemetry::setLevel,
    val busy: () -> List<BusyComponent> = StallWatchdog::openComponents,
    val translationQueue: () -> TranslationQueue.Stats? = { null },
    val providerHealth: () -> Map<TranslationEngineType, ProviderHealth> = { emptyMap() },
    val ocrHealth: () -> OcrHelperHealth? = { null },
    val unavailableHotkeys: () -> Set<String> = { emptySet() },
)

/** What one refresh read from [DebugSources]: plain values, so turning them into rows is pure. */
internal data class DebugReading(
    val telemetry: TelemetrySnapshot,
    val writerAlive: Boolean,
    /** Formatted ERROR and WARN log lines, oldest first. */
    val recentErrors: List<String>,
    val busy: List<BusyComponent>,
    val translationQueue: TranslationQueue.Stats?,
    val providerHealth: Map<TranslationEngineType, ProviderHealth>,
    val ocrHealth: OcrHelperHealth?,
    val unavailableHotkeys: Set<String>,
)

/** One line of the panel: a section title, or a label and its value. */
internal data class DebugRow(val label: String, val value: String = "", val section: Boolean = false)

/** What the window renders; [level] is null when the sources could not be read. */
internal data class DebugView(val level: LogLevel?, val rows: List<DebugRow>, val text: String)

/** Turns a [DebugReading] into Spanish rows and their monospaced text. Pure except [read]. */
internal object DebugPanelModel {
    private const val MAX_LABEL = 32
    private const val MAX_ERROR_CHARS = 160
    private const val MS_COLUMN = 6
    private val SPANISH: Locale = Locale.forLanguageTag("es-ES")
    private val FIELD = Regex("[A-Za-z][A-Za-z0-9_.]*=\\S*")
    private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    /** Calls every source once; on the reader thread. */
    fun read(sources: DebugSources): DebugReading = DebugReading(
        telemetry = sources.telemetry(),
        writerAlive = sources.writerAlive(),
        recentErrors = sources.recentErrors(TelemetryTuning.DEBUG_PANEL_ERRORS),
        busy = sources.busy(),
        translationQueue = sources.translationQueue(),
        providerHealth = sources.providerHealth(),
        ocrHealth = sources.ocrHealth(),
        unavailableHotkeys = sources.unavailableHotkeys(),
    )

    fun view(reading: DebugReading, zone: ZoneId = ZoneId.systemDefault()): DebugView {
        val rows = rows(reading, zone)
        return DebugView(reading.telemetry.level, rows, text(rows))
    }

    /** What the panel shows when reading the sources failed: the exception type only, never its message. */
    fun failure(error: Throwable): DebugView {
        val rows = listOf(DebugRow("No se pudieron leer los datos", ErrorFields.typeName(error)))
        return DebugView(null, rows, text(rows))
    }

    fun rows(reading: DebugReading, zone: ZoneId): List<DebugRow> = buildList {
        val log = reading.telemetry
        add(section("Registro"))
        add(DebugRow("Sesión", log.session))
        add(DebugRow("Nivel", log.level.name))
        add(DebugRow("En cola", "${log.queued} líneas"))
        add(DebugRow("Descartadas", log.droppedTotal.toString()))
        add(DebugRow("Destino", if (log.fallback) "stderr (respaldo)" else "fichero"))
        add(DebugRow("Escritor", if (reading.writerAlive) "activo" else "DETENIDO"))

        add(section("Vigilante"))
        add(DebugRow("En curso", reading.busy.joinToString(", ") { busy(it) }.ifEmpty { "nada" }))
        add(DebugRow("Bloqueos de la interfaz", (log.eventCounts["edt_stall"] ?: 0L).toString()))
        add(DebugRow("Atascos", (log.eventCounts["stall"] ?: 0L).toString()))

        add(section("Etapas (ms)"))
        if (log.series.isEmpty()) add(DebugRow("sin datos"))
        log.series.forEach { add(DebugRow(it.name, series(it))) }

        add(section("Traducción"))
        addAll(translation(reading.translationQueue, reading.providerHealth))

        add(section("OCR"))
        add(DebugRow("Ayudante", ocr(reading.ocrHealth, zone)))

        add(section("Atajos"))
        add(DebugRow("Sin registrar", reading.unavailableHotkeys.sorted().joinToString(", ").ifEmpty { "ninguno" }))

        add(section("Últimos errores"))
        if (reading.recentErrors.isEmpty()) add(DebugRow("ninguno"))
        reading.recentErrors.asReversed().forEach { add(errorRow(it)) }
    }

    /** Labels padded to the longest one (at most [MAX_LABEL]), a blank line before every section but the first. */
    fun text(rows: List<DebugRow>): String {
        val width = rows.filter { !it.section }.maxOfOrNull { it.label.length }?.coerceAtMost(MAX_LABEL) ?: 0
        return buildString {
            rows.forEachIndexed { index, row ->
                if (row.section) {
                    if (index > 0) append('\n')
                    append("── ").append(row.label).append(" ──\n")
                } else {
                    append((row.label.padEnd(width) + "  " + row.value).trimEnd()).append('\n')
                }
            }
        }
    }

    private fun section(name: String) = DebugRow(name, section = true)

    private fun busy(component: BusyComponent): String =
        "${component.component} ${component.openMs} ms" + if (component.stalled) " (atascado)" else ""

    private fun series(stats: SeriesStats): String =
        "p50 ${ms(stats.p50)}  p95 ${ms(stats.p95)}  máx ${ms(stats.max)}  n ${stats.count}"

    /** Whole milliseconds from 100 up, one decimal below; right-aligned in a fixed column. */
    private fun ms(value: Double): String {
        val text = if (value >= 100.0) value.roundToLong().toString() else String.format(SPANISH, "%.1f", value)
        return text.padStart(MS_COLUMN)
    }

    private fun translation(
        stats: TranslationQueue.Stats?,
        health: Map<TranslationEngineType, ProviderHealth>,
    ): List<DebugRow> {
        if (stats == null && health.isEmpty()) return listOf(DebugRow("sin datos"))
        val rows = ArrayList<DebugRow>()
        if (stats != null) {
            rows += DebugRow("Pendientes", "${stats.pendingKeys} frases")
            rows += DebugRow("En vuelo", "${stats.inFlightKeys} frases")
        }
        for (engine in TranslationEngineType.entries) {
            val load = stats?.engines?.firstOrNull { it.engine == engine }
            val parts = listOfNotNull(
                load?.let { "peticiones ${it.requests} · carriles ${it.busyLanes}/${it.lanes}" },
                health[engine]?.let(::provider),
            )
            if (parts.isNotEmpty()) rows += DebugRow(engine.name, parts.joinToString(" · "))
        }
        return rows
    }

    private fun provider(health: ProviderHealth): String = when (health) {
        ProviderHealth.Ok -> "bien"
        is ProviderHealth.Degraded -> "degradado (${health.kind})"
        is ProviderHealth.Failed -> "FALLO ${health.kind}, sin reintentos"
    }

    private fun ocr(health: OcrHelperHealth?, zone: ZoneId): String = when (health) {
        null -> "sin datos"
        OcrHelperHealth.Idle -> "inactivo"
        OcrHelperHealth.Starting -> "arrancando"
        is OcrHelperHealth.Ready -> "listo (${HealthStatusText.languageTag(health.activeLanguage) ?: "?"})"
        is OcrHelperHealth.Failed ->
            "FALLO ${health.code} desde ${CLOCK.withZone(zone).format(Instant.ofEpochMilli(health.sinceMs))}"
    }

    /**
     * `<time> <LEVEL>` and the line's `key=value` fields after its thread and session. The log carries metadata
     * only; anything else (a word without `=`) is dropped, and the value is cut to [MAX_ERROR_CHARS].
     */
    private fun errorRow(line: String): DebugRow {
        val tokens = line.split(' ')
        val stamp = tokens.getOrElse(0) { "" }
        val time = if (stamp.length >= 23 && stamp[10] == 'T') stamp.substring(11, 23) else "?"
        val fields = tokens.drop(2)
            .filter { FIELD.matches(it) && !it.startsWith("thread=") && !it.startsWith("session=") }
            .joinToString(" ")
        val value = if (fields.length > MAX_ERROR_CHARS) fields.take(MAX_ERROR_CHARS - 1) + "…" else fields
        return DebugRow("$time ${tokens.getOrElse(1) { "" }}", value)
    }
}
