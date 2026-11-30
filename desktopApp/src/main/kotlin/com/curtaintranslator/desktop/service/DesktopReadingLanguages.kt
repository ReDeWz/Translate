package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.SupportedLanguages
import java.util.prefs.Preferences

internal object DesktopReadingLanguages {
    private const val KEY = "readingPair"
    internal fun parse(stored: String?): CurtainConfig {
        val pair = stored.orEmpty().split(":")
        val valid = SupportedLanguages.all.map { it.code }
        return if (pair.size == 2 && pair[0] != pair[1] && pair.all { it in valid })
            CurtainConfig(sourceLang = pair[0], targetLang = pair[1])
        else CurtainConfig(sourceLang = "es", targetLang = "en")
    }
    fun load(): CurtainConfig = try {
        parse(Preferences.userNodeForPackage(javaClass).get(KEY, null))
    } catch (e: Exception) {
        ReadingLog.error("reading_pair_load", e); parse(null)
    }
    fun save(source: String, target: String) {
        try { Preferences.userNodeForPackage(javaClass).put(KEY, "$source:$target") }
        catch (e: Exception) { ReadingLog.error("reading_pair_save", e) }
    }
}
