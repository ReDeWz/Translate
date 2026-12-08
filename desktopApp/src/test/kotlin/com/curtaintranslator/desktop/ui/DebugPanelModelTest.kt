package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.capture.OcrFailureCode
import com.curtaintranslator.desktop.capture.OcrHelperHealth
import com.curtaintranslator.desktop.service.TranslationQueue
import com.curtaintranslator.desktop.telemetry.BusyComponent
import com.curtaintranslator.desktop.telemetry.LogLevel
import com.curtaintranslator.desktop.telemetry.SeriesStats
import com.curtaintranslator.desktop.telemetry.TelemetrySnapshot
import com.curtaintranslator.desktop.telemetry.TelemetryTuning
import com.curtaintranslator.desktop.translation.ProviderErrorKind
import com.curtaintranslator.desktop.translation.ProviderHealth
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class DebugPanelModelTest {
    private val snapshot = TelemetrySnapshot(
        session = "k3f9",
        level = LogLevel.DEBUG,
        queued = 3,
        droppedTotal = 92,
        fallback = false,
        series = listOf(
            SeriesStats("ocr_stages.recognizeMs", count = 136, window = 136, p50 = 300.94, p95 = 891.2, max = 1130.0),
            SeriesStats("provider_batch.queuedMs", count = 40, window = 40, p50 = 0.0, p95 = 9.26, max = 12.5),
        ),
        eventCounts = mapOf("edt_stall" to 2L, "stall" to 1L, "ocr_stages" to 136L),
    )

    private val errors = listOf(
        "2026-12-07T20:15:03.123+01:00 WARN thread=curtain-stall-watchdog session=k3f9 event=edt_stall ms=140 at=A.b:1",
        "2026-12-07T20:15:04.456+01:00 ERROR thread=AWT-EventQueue-0 session=k3f9 scan=42 event=error stage=paint " +
            "type=IllegalStateException at=Paint.run:7 cause=none",
    )

    private val full = DebugReading(
        telemetry = snapshot,
        writerAlive = true,
        recentErrors = errors,
        busy = listOf(BusyComponent("ocr", 120, stalled = false), BusyComponent("coordinator", 3_400, stalled = true)),
        translationQueue = TranslationQueue.Stats(
            pendingKeys = 4,
            inFlightKeys = 9,
            engines = listOf(
                TranslationQueue.EngineLoad(FAST_WEB, requests = 2, busyLanes = 2, lanes = 3),
                TranslationQueue.EngineLoad(OLLAMA_LOCAL, requests = 0, busyLanes = 0, lanes = 1),
                TranslationQueue.EngineLoad(DEEPL_API, requests = 3, busyLanes = 1, lanes = 1),
            ),
        ),
        providerHealth = mapOf(
            FAST_WEB to ProviderHealth.Degraded(ProviderErrorKind.THROTTLED, sinceMs = 5),
            OLLAMA_LOCAL to ProviderHealth.Ok,
            DEEPL_API to ProviderHealth.Failed(ProviderErrorKind.AUTH),
        ),
        // 2026-12-07T19:15:02Z
        ocrHealth = OcrHelperHealth.Failed(OcrFailureCode.NO_LANGUAGE_PACK, sinceMs = 1_796_670_902_000),
        unavailableHotkeys = setOf("Alt+Shift+T", "Alt+Shift+C"),
    )

    private fun section(name: String) = DebugRow(name, section = true)

    @Test
    fun aFullReadingBecomesTheseRows() {
        val view = DebugPanelModel.view(full, ZoneOffset.UTC)

        assertEquals(LogLevel.DEBUG, view.level)
        assertEquals(
            listOf(
                section("Registro"),
                DebugRow("Sesión", "k3f9"),
                DebugRow("Nivel", "DEBUG"),
                DebugRow("En cola", "3 líneas"),
                DebugRow("Descartadas", "92"),
                DebugRow("Destino", "fichero"),
                DebugRow("Escritor", "activo"),
                section("Vigilante"),
                DebugRow("En curso", "ocr 120 ms, coordinator 3400 ms (atascado)"),
                DebugRow("Bloqueos de la interfaz", "2"),
                DebugRow("Atascos", "1"),
                section("Etapas (ms)"),
                DebugRow("ocr_stages.recognizeMs", "p50    301  p95    891  máx   1130  n 136"),
                DebugRow("provider_batch.queuedMs", "p50    0,0  p95    9,3  máx   12,5  n 40"),
                section("Traducción"),
                DebugRow("Pendientes", "4 frases"),
                DebugRow("En vuelo", "9 frases"),
                DebugRow("FAST_WEB", "peticiones 2 · carriles 2/3 · degradado (THROTTLED)"),
                DebugRow("OLLAMA_LOCAL", "peticiones 0 · carriles 0/1 · bien"),
                DebugRow("DEEPL_API", "peticiones 3 · carriles 1/1 · FALLO AUTH, sin reintentos"),
                section("OCR"),
                DebugRow("Ayudante", "FALLO NO_LANGUAGE_PACK desde 19:15:02"),
                section("Atajos"),
                DebugRow("Sin registrar", "Alt+Shift+C, Alt+Shift+T"),
                section("Últimos errores"),
                DebugRow("20:15:04.456 ERROR", "scan=42 event=error stage=paint type=IllegalStateException at=Paint.run:7 cause=none"),
                DebugRow("20:15:03.123 WARN", "event=edt_stall ms=140 at=A.b:1"),
            ),
            view.rows,
        )
    }

    @Test
    fun missingSourcesShowNoDataInsteadOfZeros() {
        val empty = DebugReading(
            telemetry = snapshot.copy(fallback = true, series = emptyList(), eventCounts = emptyMap()),
            writerAlive = false,
            recentErrors = emptyList(),
            busy = emptyList(),
            translationQueue = null,
            providerHealth = emptyMap(),
            ocrHealth = null,
            unavailableHotkeys = emptySet(),
        )

        val rows = DebugPanelModel.view(empty, ZoneOffset.UTC).rows

        assertEquals(DebugRow("Destino", "stderr (respaldo)"), rows.single { it.label == "Destino" })
        assertEquals(DebugRow("Escritor", "DETENIDO"), rows.single { it.label == "Escritor" })
        assertEquals(DebugRow("En curso", "nada"), rows.single { it.label == "En curso" })
        assertEquals(DebugRow("Bloqueos de la interfaz", "0"), rows.single { it.label == "Bloqueos de la interfaz" })
        val after = { name: String -> rows[rows.indexOf(section(name)) + 1] }
        assertEquals(DebugRow("sin datos"), after("Etapas (ms)"))
        assertEquals(DebugRow("sin datos"), after("Traducción"))
        assertEquals(DebugRow("Ayudante", "sin datos"), after("OCR"))
        assertEquals(DebugRow("Sin registrar", "ninguno"), after("Atajos"))
        assertEquals(DebugRow("ninguno"), rows.last())
        assertEquals(section("Últimos errores"), rows[rows.size - 2])
    }

    @Test
    fun recentErrorsKeepOnlyKeyValueMetadataAndAreCut() {
        val line = "2026-12-07T20:15:03.123+01:00 WARN thread=x session=k3f9 event=warn stage=ocr free text here " +
            "reason=" + "a".repeat(300)
        val row = DebugPanelModel.view(full.copy(recentErrors = listOf(line), ocrHealth = OcrHelperHealth.Ready("es-ES")), ZoneOffset.UTC)
            .rows.last()

        assertEquals("20:15:03.123 WARN", row.label)
        assertEquals(160, row.value.length)
        assertEquals("event=warn stage=ocr reason=aaa", row.value.take(31))
        assertFalse("free" in row.value || "thread=" in row.value || "session=" in row.value, row.value)
    }

    @Test
    fun otherOcrStatesAndTheFailureView() {
        fun ocr(health: OcrHelperHealth) =
            DebugPanelModel.view(full.copy(ocrHealth = health), ZoneOffset.UTC).rows.single { it.label == "Ayudante" }.value

        assertEquals("inactivo", ocr(OcrHelperHealth.Idle))
        assertEquals("arrancando", ocr(OcrHelperHealth.Starting))
        assertEquals("listo (es-ES)", ocr(OcrHelperHealth.Ready("es-ES")))

        val failed = DebugPanelModel.failure(IllegalStateException("secret"))
        assertNull(failed.level)
        assertEquals(listOf(DebugRow("No se pudieron leer los datos", "IllegalStateException")), failed.rows)
        assertFalse("secret" in failed.text)
    }

    @Test
    fun textAlignsValuesAfterTheLongestLabelAndSeparatesSections() {
        val text = DebugPanelModel.text(
            listOf(section("Registro"), DebugRow("Sesión", "k3f9"), DebugRow("Descartadas", "92"), section("OCR"), DebugRow("sin datos")),
        )

        assertEquals("── Registro ──\nSesión       k3f9\nDescartadas  92\n\n── OCR ──\nsin datos\n", text)
    }

    @Test
    fun readAsksEverySourceAndTheConfiguredNumberOfErrors() {
        var errorLimit = -1
        val sources = DebugSources(
            telemetry = { snapshot },
            recentErrors = { limit -> errorLimit = limit; errors },
            writerAlive = { false },
            setLevel = {},
            busy = { full.busy },
            translationQueue = { full.translationQueue },
            providerHealth = { full.providerHealth },
            ocrHealth = { full.ocrHealth },
            unavailableHotkeys = { full.unavailableHotkeys },
        )

        assertEquals(full.copy(writerAlive = false), DebugPanelModel.read(sources))
        assertEquals(TelemetryTuning.DEBUG_PANEL_ERRORS, errorLimit)
    }


    @Test
    fun anOcrLanguageThatIsNotATagIsNotShown() {
        val row = DebugPanelModel.view(full.copy(ocrHealth = OcrHelperHealth.Ready("es ES\nC:\\Users")), ZoneOffset.UTC)
            .rows.single { it.label == "Ayudante" }.value
        assertEquals("listo (?)", row)
    }
}
