package com.curtaintranslator.desktop.telemetry

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class LogSettingsTest {
    private fun resolve(properties: Map<String, String>, env: Map<String, String>) =
        LogSettings.resolve(property = { properties[it] }, env = { env[it] })

    @Test
    fun curtainLogDirOverridesTheDefaultLocation() {
        val settings = resolve(
            mapOf("curtain.log.dir" to "D:\\scratch\\logs", "java.io.tmpdir" to "T:\\tmp"),
            mapOf("LOCALAPPDATA" to "C:\\Users\\u\\AppData\\Local"),
        )

        assertEquals(File("D:\\scratch\\logs"), settings.dir)
    }

    @Test
    fun defaultsToLocalAppDataThenTheTemporaryDirectory() {
        assertEquals(
            File("C:\\Users\\u\\AppData\\Local", "CurtainTranslator/logs"),
            resolve(mapOf("java.io.tmpdir" to "T:\\tmp"), mapOf("LOCALAPPDATA" to "C:\\Users\\u\\AppData\\Local")).dir,
        )
        assertEquals(File("T:\\tmp", "CurtainTranslator/logs"), resolve(mapOf("java.io.tmpdir" to "T:\\tmp"), emptyMap()).dir)
    }

    @Test
    fun curtainLogLevelSelectsTheStartupLevelAndUnknownValuesKeepInfo() {
        assertEquals(LogLevel.INFO, resolve(emptyMap(), emptyMap()).level)
        assertEquals(LogLevel.DEBUG, resolve(mapOf("curtain.log.level" to "debug"), emptyMap()).level)
        assertEquals(LogLevel.INFO, resolve(mapOf("curtain.log.level" to "loud"), emptyMap()).level)
    }

    @Test
    fun theTestTaskPointsTheLogDirectoryIntoTheBuildDirectory() {
        val dir = System.getProperty("curtain.log.dir")
        assertEquals(true, dir?.replace('\\', '/')?.contains("/desktopApp/build/"), "curtain.log.dir=$dir")
        assertEquals(File(dir!!), LogSettings.resolve().dir)
    }
}
