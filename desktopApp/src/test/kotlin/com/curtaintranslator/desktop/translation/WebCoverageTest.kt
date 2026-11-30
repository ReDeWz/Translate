package com.curtaintranslator.desktop.translation

import java.net.URLEncoder
import kotlin.test.*

class WebCoverageTest {
    private val web = FastWebTranslationProvider.Companion

    @Test fun unindexedMissingEntryCannotShiftATranslationOntoAnotherLabel() {
        val keys = listOf("Filter","Sort","Read")
        assertTrue(web.parseBatchTranslateResponse("""["Filtro","Leer"]""",keys).isEmpty())
        assertEquals(mapOf("Filter" to "Filtro", "Read" to "Leer"),
            web.parseBatchTranslateResponse("""["Filtro",null,"Leer"]""",keys))
    }

    @Test fun multilingualParagraphFitsActualWireBudgetAndIsNeverPublishedInPart() {
        val text = ("\u00bfD\u00f3nde?\n  Caf\u00e9 & th\u00e9 + 50% \uD83D\uDCD6  " + "\u00e9".repeat(30)).repeat(6)
        val parts = web.splitText(text,50)
        assertEquals(text,parts.joinToString("") { it.first+it.second })
        val keys = parts.map { it.first }.filter(String::isNotEmpty).distinct()
        for (key in keys) {
            assertFalse(key.first().isLowSurrogate() || key.last().isHighSurrogate())
            assertTrue(URLEncoder.encode(key,Charsets.UTF_8).length<=50)
        }
        val chunks = web.partitionIntoBatches(keys,3,52)
        assertTrue(chunks.all { it.size <= 3 && it.joinToString("&") { s -> "q="+URLEncoder.encode(s,Charsets.UTF_8) }.length<=52 })
        val plan = mapOf(text to parts)
        val values = keys.associateWith { it }
        assertEquals(mapOf(text to text),web.assemble(plan,values))
        assertTrue(web.assemble(plan, values - keys.last()).isEmpty())
    }
}
