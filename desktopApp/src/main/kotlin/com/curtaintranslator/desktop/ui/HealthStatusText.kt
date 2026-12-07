package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.capture.OcrFailureCode
import com.curtaintranslator.desktop.capture.OcrHelperHealth
import com.curtaintranslator.desktop.translation.ProviderErrorKind
import com.curtaintranslator.desktop.translation.ProviderHealth
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** How the panel marks a status line; the text alone carries the meaning, the tone only colours its dot. */
internal enum class HealthTone { OK, PENDING, WARNING, ERROR }

/** One line of the panel's status card. */
internal data class HealthLine(val text: String, val tone: HealthTone)

/** The status card: the OCR helper, the active translation engine and the global hotkeys. */
internal data class HealthLines(val ocr: HealthLine, val translation: HealthLine, val hotkeys: HealthLine)

/**
 * Spanish panel text for the typed health states (S1). Pure: no Swing and no clock of its own. A line is built only
 * from enums, a checked OCR language tag and known hotkey labels, so it never carries OCR text, a translation, a
 * URL, a key or a path.
 */
internal object HealthStatusText {
    fun lines(
        ocr: OcrHelperHealth,
        engine: TranslationEngineType,
        provider: ProviderHealth?,
        deepLKeyMissing: Boolean,
        unavailableHotkeys: Set<String>,
        zone: ZoneId = ZoneId.systemDefault(),
    ) = HealthLines(
        ocr(ocr, zone),
        translation(engine, provider ?: ProviderHealth.Ok, deepLKeyMissing),
        hotkeys(unavailableHotkeys),
    )

    fun ocr(health: OcrHelperHealth, zone: ZoneId = ZoneId.systemDefault()): HealthLine = when (health) {
        OcrHelperHealth.Idle -> HealthLine("OCR de Windows sin iniciar", HealthTone.PENDING)
        OcrHelperHealth.Starting -> HealthLine("Iniciando el OCR de Windows…", HealthTone.PENDING)
        is OcrHelperHealth.Ready ->
            HealthLine(languageTag(health.activeLanguage)?.let { "Listo · idioma $it" } ?: "Listo", HealthTone.OK)
        is OcrHelperHealth.Failed -> HealthLine(
            "${failure(health.code)} · desde las ${CLOCK.withZone(zone).format(Instant.ofEpochMilli(health.sinceMs))}",
            if (health.code in KEEPS_WORKING) HealthTone.WARNING else HealthTone.ERROR,
        )
    }

    /** What went wrong with the OCR helper, in the user's terms. */
    fun failure(code: OcrFailureCode): String = when (code) {
        OcrFailureCode.HELPER_MISSING -> "No se encuentra el ayudante de OCR: vuelve a instalar la app"
        OcrFailureCode.NO_LANGUAGE_PACK -> "Windows no tiene idiomas de OCR: añade uno en Configuración > Hora e idioma"
        OcrFailureCode.PROTOCOL_MISMATCH -> "El ayudante de OCR es de otra versión: vuelve a instalar la app"
        OcrFailureCode.STARTUP_FAILED -> "El OCR de Windows no pudo arrancar"
        OcrFailureCode.STARTUP_TIMEOUT -> "El OCR de Windows tardó demasiado en arrancar"
        OcrFailureCode.REQUEST_TIMEOUT -> "El OCR tardó demasiado con un fotograma; se reintenta"
        OcrFailureCode.HELPER_EXITED -> "El ayudante de OCR se cerró; se reinicia en el próximo escaneo"
        OcrFailureCode.BAD_HEADER -> "El OCR rechazó un fotograma y sigue funcionando"
        OcrFailureCode.BAD_HEADER_FATAL -> "El ayudante de OCR se cerró por un fotograma dañado"
        OcrFailureCode.RECOGNITION_ERROR -> "El OCR de Windows falló con un fotograma"
        OcrFailureCode.MAP_UNAVAILABLE -> "Sin memoria compartida: el OCR sigue por la tubería, algo más lento"
        OcrFailureCode.LANGUAGE_FAILED -> "El OCR no pudo cambiar al idioma de origen"
        OcrFailureCode.INPUT_UNREADABLE -> "El OCR no pudo leer una imagen"
        OcrFailureCode.HELPER_FATAL -> "El ayudante de OCR se cerró por un error interno"
    }

    /** The active engine's health; a DeepL engine without a key is a setup step, whatever the queue last saw. */
    fun translation(engine: TranslationEngineType, health: ProviderHealth, deepLKeyMissing: Boolean = false): HealthLine {
        val name = engineName(engine)
        if (engine == TranslationEngineType.DEEPL_API && deepLKeyMissing) {
            return HealthLine("$name · falta la clave: escríbela en Clave API", HealthTone.WARNING)
        }
        return when (health) {
            ProviderHealth.Ok -> HealthLine("$name · sin errores", HealthTone.OK)
            is ProviderHealth.Degraded -> HealthLine("$name · ${problem(health.kind)}; se reintenta", HealthTone.WARNING)
            is ProviderHealth.Failed ->
                HealthLine("$name detenido · ${problem(health.kind)}. ${remedy(engine, health.kind)}", HealthTone.ERROR)
        }
    }

    /** What a provider error means, in the user's terms. */
    fun problem(kind: ProviderErrorKind): String = when (kind) {
        ProviderErrorKind.AUTH -> "clave no válida o acceso denegado"
        ProviderErrorKind.QUOTA -> "cuota agotada"
        ProviderErrorKind.THROTTLED -> "demasiadas peticiones"
        ProviderErrorKind.SERVER -> "error del servidor"
        ProviderErrorKind.PARSE -> "respuesta ilegible"
        ProviderErrorKind.NETWORK -> "sin conexión o sin respuesta a tiempo"
        ProviderErrorKind.MISSING_MODEL -> "el modelo de Ollama no está instalado"
    }

    /** Hotkeys Windows did not accept, in the panel's order, with the Spanish key name. */
    fun hotkeys(unavailable: Set<String>): HealthLine {
        val missing = GlobalHotkeyAction.entries.filter { it.shortcutLabel in unavailable }
            .map { it.shortcutLabel.replace("Shift", "Mayús") }
        return when {
            missing.isEmpty() -> HealthLine("Todos los atajos funcionan", HealthTone.OK)
            missing.size == GlobalHotkeyAction.entries.size ->
                HealthLine("Ningún atajo funciona: usa los botones del panel", HealthTone.ERROR)
            missing.size == 1 -> HealthLine("No funciona ${missing[0]}: puede que otra aplicación ya lo use", HealthTone.WARNING)
            else -> {
                if (missing.size <= ControlTuning.HEALTH_HOTKEYS_WITH_REASON) {
                    val list = "${missing.dropLast(1).joinToString(", ")} y ${missing.last()}"
                    HealthLine("No funcionan $list: puede que otra aplicación ya los use", HealthTone.WARNING)
                } else {
                    // A long list names only the letters, so the line still fits two rows at the window's
                    // minimum width.
                    val keys = missing.map { it.substringAfterLast('+') }
                    val letters = "${keys.dropLast(1).joinToString(", ")} y ${keys.last()}"
                    HealthLine("No funcionan los atajos Alt+Mayús con $letters", HealthTone.WARNING)
                }
            }
        }
    }

    private fun remedy(engine: TranslationEngineType, kind: ProviderErrorKind): String = when (kind) {
        ProviderErrorKind.AUTH ->
            if (engine == TranslationEngineType.DEEPL_API) "Revisa la clave y pulsa Escanear ya" else RETRY
        ProviderErrorKind.QUOTA -> "Cambia de motor o pulsa Escanear ya más tarde"
        ProviderErrorKind.MISSING_MODEL -> "Instálalo en Ollama o elige otro modelo"
        ProviderErrorKind.THROTTLED, ProviderErrorKind.SERVER, ProviderErrorKind.PARSE, ProviderErrorKind.NETWORK -> RETRY
    }

    private fun engineName(engine: TranslationEngineType): String = when (engine) {
        TranslationEngineType.FAST_WEB -> "Rápido Gratis"
        TranslationEngineType.OLLAMA_LOCAL -> "Ollama"
        TranslationEngineType.DEEPL_API -> "DeepL"
    }

    /** A BCP-47 style tag such as `en-US`, or null for anything else the helper might send. */
    private fun languageTag(tag: String): String? = tag.takeIf {
        it.length in 1..ControlTuning.HEALTH_MAX_LANGUAGE_TAG && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' }
    }

    private const val RETRY = "Pulsa Escanear ya para reintentar"
    private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern(ControlTuning.HEALTH_CLOCK_PATTERN)

    /** Failures after which the helper keeps working or is restarted by the next scan. */
    private val KEEPS_WORKING = setOf(
        OcrFailureCode.REQUEST_TIMEOUT, OcrFailureCode.HELPER_EXITED, OcrFailureCode.BAD_HEADER,
        OcrFailureCode.RECOGNITION_ERROR, OcrFailureCode.MAP_UNAVAILABLE, OcrFailureCode.INPUT_UNREADABLE,
    )
}
