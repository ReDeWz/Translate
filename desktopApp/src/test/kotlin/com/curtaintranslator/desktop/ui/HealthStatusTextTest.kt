package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.capture.OcrFailureCode
import com.curtaintranslator.desktop.capture.OcrHelperHealth
import com.curtaintranslator.desktop.translation.ProviderErrorKind
import com.curtaintranslator.desktop.translation.ProviderHealth
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.translation.TranslationEngineType.DEEPL_API
import com.curtaintranslator.desktop.translation.TranslationEngineType.FAST_WEB
import com.curtaintranslator.desktop.translation.TranslationEngineType.OLLAMA_LOCAL
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import java.time.Instant
import java.time.ZoneOffset
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HealthStatusTextTest {
    private val utc = ZoneOffset.UTC
    private val since = Instant.parse("2026-12-07T14:32:10Z").toEpochMilli()

    @Test
    fun ocrHelperStatesReadAsShortSpanishLines() {
        assertEquals(HealthLine("OCR de Windows sin iniciar", HealthTone.PENDING), HealthStatusText.ocr(OcrHelperHealth.Idle, utc))
        assertEquals(HealthLine("Iniciando el OCR de Windows…", HealthTone.PENDING), HealthStatusText.ocr(OcrHelperHealth.Starting, utc))
        assertEquals(HealthLine("Listo · idioma en-US", HealthTone.OK), HealthStatusText.ocr(OcrHelperHealth.Ready("en-US"), utc))
        assertEquals(
            HealthLine("No se encuentra el ayudante de OCR: vuelve a instalar la app · desde las 14:32", HealthTone.ERROR),
            HealthStatusText.ocr(OcrHelperHealth.Failed(OcrFailureCode.HELPER_MISSING, since), utc),
        )
        assertEquals(
            HealthLine("Windows no tiene idiomas de OCR: añade uno en Configuración > Hora e idioma · desde las 14:32", HealthTone.ERROR),
            HealthStatusText.ocr(OcrHelperHealth.Failed(OcrFailureCode.NO_LANGUAGE_PACK, since), utc),
        )
        assertEquals(
            HealthLine("Sin memoria compartida: el OCR sigue por la tubería, algo más lento · desde las 14:32", HealthTone.WARNING),
            HealthStatusText.ocr(OcrHelperHealth.Failed(OcrFailureCode.MAP_UNAVAILABLE, since), utc),
        )
    }

    @Test
    fun everyOcrFailureCodeHasItsOwnMessageAndATone() {
        val lines = OcrFailureCode.entries.associateWith { HealthStatusText.ocr(OcrHelperHealth.Failed(it, since), utc) }
        assertEquals(OcrFailureCode.entries.size, lines.values.map { it.text }.distinct().size)
        lines.forEach { (code, line) ->
            assertTrue(line.text.endsWith(" · desde las 14:32"), "$code: ${line.text}")
            assertTrue(line.tone == HealthTone.ERROR || line.tone == HealthTone.WARNING, "$code: ${line.tone}")
            assertFalse(code.name in line.text, "$code shows its code instead of a message")
        }
        // A helper that keeps working, or is restarted by the next scan, is a warning; one that cannot start is an error.
        val warnings = lines.filterValues { it.tone == HealthTone.WARNING }.keys
        assertEquals(setOf(OcrFailureCode.REQUEST_TIMEOUT, OcrFailureCode.HELPER_EXITED, OcrFailureCode.BAD_HEADER,
            OcrFailureCode.RECOGNITION_ERROR, OcrFailureCode.MAP_UNAVAILABLE, OcrFailureCode.INPUT_UNREADABLE), warnings)
    }

    @Test
    fun anUnexpectedLanguageTagIsNeverShown() {
        for (tag in listOf("C:\\Users\\me", "https://x.test/a", "es ES", "", "a".repeat(40))) {
            assertEquals(HealthLine("Listo", HealthTone.OK), HealthStatusText.ocr(OcrHelperHealth.Ready(tag), utc), tag)
        }
    }

    @Test
    fun providerHealthOfTheActiveEngineReadsAsShortSpanishLines() {
        assertEquals(HealthLine("Rápido Gratis · sin errores", HealthTone.OK), HealthStatusText.translation(FAST_WEB, ProviderHealth.Ok))
        assertEquals(
            HealthLine("Rápido Gratis · demasiadas peticiones; se reintenta", HealthTone.WARNING),
            HealthStatusText.translation(FAST_WEB, ProviderHealth.Degraded(ProviderErrorKind.THROTTLED, sinceMs = 5)),
        )
        assertEquals(
            HealthLine("Rápido Gratis detenido · clave no válida o acceso denegado. Pulsa Escanear ya para reintentar", HealthTone.ERROR),
            HealthStatusText.translation(FAST_WEB, ProviderHealth.Failed(ProviderErrorKind.AUTH)),
        )
        assertEquals(
            HealthLine("DeepL detenido · clave no válida o acceso denegado. Revisa la clave y pulsa Escanear ya", HealthTone.ERROR),
            HealthStatusText.translation(DEEPL_API, ProviderHealth.Failed(ProviderErrorKind.AUTH)),
        )
        assertEquals(
            HealthLine("DeepL detenido · cuota agotada. Cambia de motor o pulsa Escanear ya más tarde", HealthTone.ERROR),
            HealthStatusText.translation(DEEPL_API, ProviderHealth.Failed(ProviderErrorKind.QUOTA)),
        )
        assertEquals(
            HealthLine("Ollama detenido · el modelo de Ollama no está instalado. Instálalo en Ollama o elige otro modelo", HealthTone.ERROR),
            HealthStatusText.translation(OLLAMA_LOCAL, ProviderHealth.Failed(ProviderErrorKind.MISSING_MODEL)),
        )
        // No key yet is a setup step, not a refused key.
        assertEquals(
            HealthLine("DeepL · falta la clave: escríbela en Clave API", HealthTone.WARNING),
            HealthStatusText.translation(DEEPL_API, ProviderHealth.Failed(ProviderErrorKind.AUTH), deepLKeyMissing = true),
        )
        assertEquals(HealthLine("Rápido Gratis · sin errores", HealthTone.OK),
            HealthStatusText.translation(FAST_WEB, ProviderHealth.Ok, deepLKeyMissing = true))
    }

    @Test
    fun everyProviderErrorKindHasItsOwnMessage() {
        val degraded = ProviderErrorKind.entries.map { HealthStatusText.translation(FAST_WEB, ProviderHealth.Degraded(it, 0)).text }
        assertEquals(ProviderErrorKind.entries.size, degraded.distinct().size, degraded.toString())
        val expected = mapOf(
            ProviderErrorKind.AUTH to "clave no válida o acceso denegado",
            ProviderErrorKind.QUOTA to "cuota agotada",
            ProviderErrorKind.THROTTLED to "demasiadas peticiones",
            ProviderErrorKind.SERVER to "error del servidor",
            ProviderErrorKind.PARSE to "respuesta ilegible",
            ProviderErrorKind.NETWORK to "sin conexión o sin respuesta a tiempo",
            ProviderErrorKind.MISSING_MODEL to "el modelo de Ollama no está instalado",
        )
        assertEquals(expected, ProviderErrorKind.entries.associateWith { HealthStatusText.problem(it) })
    }

    @Test
    fun unavailableHotkeysAreListedInPanelOrderWithTheSpanishKeyName() {
        assertEquals(HealthLine("Todos los atajos funcionan", HealthTone.OK), HealthStatusText.hotkeys(emptySet()))
        assertEquals(
            HealthLine("No funciona Alt+Mayús+T: puede que otra aplicación ya lo use", HealthTone.WARNING),
            HealthStatusText.hotkeys(setOf("Alt+Shift+T")),
        )
        assertEquals(
            HealthLine("No funcionan Alt+Mayús+T, Alt+Mayús+R y Alt+Mayús+G: puede que otra aplicación ya los use", HealthTone.WARNING),
            HealthStatusText.hotkeys(linkedSetOf("Alt+Shift+G", "Alt+Shift+R", "Alt+Shift+T")),
        )
        // Four or more name only the letters, so the line still fits two rows at the window's minimum width.
        assertEquals(
            HealthLine("No funcionan los atajos Alt+Mayús con T, I, L, R, P, C y G", HealthTone.WARNING),
            HealthStatusText.hotkeys(GlobalHotkeyAction.entries.dropLast(1).map { it.shortcutLabel }.toSet()),
        )
        assertEquals(
            HealthLine("No funcionan los atajos Alt+Mayús con T, I, L y R", HealthTone.WARNING),
            HealthStatusText.hotkeys(linkedSetOf("Alt+Shift+R", "Alt+Shift+L", "Alt+Shift+I", "Alt+Shift+T")),
        )
        assertEquals(
            HealthLine("Ningún atajo funciona: usa los botones del panel", HealthTone.ERROR),
            HealthStatusText.hotkeys(GlobalHotkeyAction.entries.map { it.shortcutLabel }.toSet()),
        )
        // Only known hotkey labels ever reach the panel.
        assertEquals(HealthLine("Todos los atajos funcionan", HealthTone.OK), HealthStatusText.hotkeys(setOf("C:\\secret")))
    }

    @Test
    fun noLineCarriesAPathAUrlOrAKey() {
        val ocr = listOf(OcrHelperHealth.Idle, OcrHelperHealth.Starting, OcrHelperHealth.Ready("es-ES")) +
            OcrFailureCode.entries.map { OcrHelperHealth.Failed(it, since) }
        val providers = listOf(ProviderHealth.Ok) + ProviderErrorKind.entries.flatMap {
            listOf(ProviderHealth.Degraded(it, 0), ProviderHealth.Failed(it))
        }
        for (o in ocr) for (engine in TranslationEngineType.entries) for (p in providers) for (missing in listOf(false, true)) {
            val lines = HealthStatusText.lines(o, engine, p, missing, setOf("Alt+Shift+T"), utc)
            for (line in listOf(lines.ocr, lines.translation, lines.hotkeys)) {
                assertFalse(Regex("""[\\/]|https?:|\.exe|\.dll""").containsMatchIn(line.text), line.text)
            }
        }
    }

    @Test
    fun theStatusCardShowsExactlyTheLinesItIsGiven() = SwingUtilities.invokeAndWait {
        val card = HealthCard()
        val first = HealthLines(
            HealthLine("Listo · idioma es-ES", HealthTone.OK),
            HealthLine("Rápido Gratis · sin errores", HealthTone.OK),
            HealthLine("Todos los atajos funcionan", HealthTone.OK),
        )
        card.render(first)
        assertEquals(listOf(first.ocr.text, first.translation.text, first.hotkeys.text), card.shown)
        val okDot = card.dots[0]
        assertSame(okDot, card.dots[2])

        val failed = first.copy(translation = HealthLine("DeepL detenido · cuota agotada. Cambia de motor o pulsa Escanear ya más tarde", HealthTone.ERROR))
        card.render(failed)
        assertEquals(failed.translation.text, card.shown[1])
        assertNotSame(okDot, card.dots[1])
        assertSame(okDot, card.dots[0])
    }
}
