package com.curtaintranslator.desktop.util

import java.io.File
import java.util.logging.FileHandler
import java.util.logging.Logger
import java.util.logging.SimpleFormatter

/** Metadata only: never pass OCR text, response bodies, URLs, keys, paths or exception messages. */
internal object ReadingLog {
    private val log = Logger.getLogger("curtain.reading").apply {
        try {
            val dir = File(System.getenv("LOCALAPPDATA") ?: System.getProperty("java.io.tmpdir"), "CurtainTranslator/logs")
            dir.mkdirs()
            addHandler(FileHandler(File(dir, "reading-%g.log").absolutePath, 512_000, 3, true).apply {
                formatter = SimpleFormatter()
            })
        } catch (e: Exception) {
            warning("event=log_open_failed type=${e.javaClass.simpleName}")
        }
    }
    fun event(fields: String) = log.info(fields)
    fun error(stage: String, e: Throwable) = log.warning("event=error stage=$stage type=${e.javaClass.simpleName}")
}

