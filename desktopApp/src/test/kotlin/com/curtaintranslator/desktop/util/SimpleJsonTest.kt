package com.curtaintranslator.desktop.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SimpleJsonTest {

    @Test
    fun parsesNestedObjectsArraysAndUnicodeEscapes() {
        val raw = """{"ok":true,"ms":42.5,"items":["Español \u00e1\u00f1",null,false,{"nested":-12}]}"""
        val obj = SimpleJson.parseObject(raw)
        assertEquals(true, obj["ok"])
        assertEquals(42.5, obj["ms"])
        val items = obj["items"] as List<*>
        assertEquals("Español áñ", items[0])
        assertEquals(null, items[1])
        assertEquals(false, items[2])
        val nested = items[3] as Map<*, *>
        assertEquals(-12.0, nested["nested"])
    }

    @Test
    fun escapesSpecialCharactersProperly() {
        val escaped = SimpleJson.escape("Line 1\n\"Quote\" \\ slash")
        assertTrue(escaped.contains("\\n"))
        assertTrue(escaped.contains("\\\"Quote\\\""))
        assertTrue(escaped.contains("\\\\"))
    }
}
