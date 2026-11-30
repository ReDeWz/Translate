package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.service.DesktopReadingLanguages
import com.curtaintranslator.shared.model.BoundingBox
import kotlin.test.*

class FormLabelsTest {
    private fun block(s: String, x: Int, y: Int = 50): OcrTextBlock {
        val box = BoundingBox(x.toFloat(),y.toFloat(),x+55f,y+15f)
        return OcrTextBlock(box, s, 1, 15f, listOf(listOf(OcrWord(box,s))))
    }

    @Test fun resolvesAFormWithoutOverridingDialogueOrDistantMatches() {
        val prose = block("Orden",100,720)
        val form = listOf("Ordenar por","Orden","Filtrar","Aleatorio","Sin aho").mapIndexed { i, s -> block(s, i*100) }
        val result = FormLabels.resolve(form + prose, "es", "en")
        assertEquals(listOf("Sort by","Order","Filter","Random","No year"), form.map { result[it] })
        assertNull(result[prose])
        assertTrue(FormLabels.resolve(listOf(form[1]), "es", "en").isEmpty())
        assertTrue(FormLabels.resolve(form, "es", "de").isEmpty())
    }

    @Test fun allSixReadingPairsUseTheSelectedSource() {
        val forms = mapOf("es" to listOf("Ordenar por","Orden","Filtrar","Aleatorio"),
            "en" to listOf("Sort by","Order","Filter","Random"), "fr" to listOf("Trier par","Ordre","Filtrer","Aléatoire"))
        for ((src, strings) in forms) for ((dst, expected) in forms) if (src != dst) {
            val blocks = strings.mapIndexed { i, s -> block(s,i*60) }
            val localized = FormLabels.resolve(blocks,src,dst)
            assertEquals(expected, blocks.map { localized[it] }, "$src->$dst")
        }
    }

    @Test fun readingDirectionIsRestoredAsOneValidatedPair() {
        val restored = DesktopReadingLanguages.parse("fr:es")
        assertEquals("fr", restored.sourceLang); assertEquals("es", restored.targetLang)
        for (invalid in listOf(null,"","es:es","bad:en","en:es:fr")) {
            val defaults = DesktopReadingLanguages.parse(invalid)
            assertEquals("es", defaults.sourceLang); assertEquals("en", defaults.targetLang)
        }
    }
}
