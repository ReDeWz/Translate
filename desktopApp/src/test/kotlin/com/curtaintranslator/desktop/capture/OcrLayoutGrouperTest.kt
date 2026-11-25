package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OcrLayoutGrouperTest {

    @Test
    fun splitsSideBySideObsidianCardsIntoSeparateBlocks() {
        val row = OcrRawLine(
            words = listOf(
                OcrWord(BoundingBox(360f, 200f, 415f, 218f), "Smart"),
                OcrWord(BoundingBox(420f, 200f, 510f, 218f), "Connections"),
                OcrWord(BoundingBox(760f, 200f, 810f, 218f), "Juggl"),
                OcrWord(BoundingBox(1120f, 200f, 1195f, 218f), "Waypoint"),
            ),
        )

        val blocks = OcrLayoutGrouper.groupLines(listOf(row))
        assertEquals(3, blocks.size)
        assertEquals("Smart Connections", blocks[0].text)
        assertEquals("Juggl", blocks[1].text)
        assertEquals("Waypoint", blocks[2].text)
    }

    @Test
    fun groupsMultiLineCardParagraphWhileKeepingHeadingSeparate() {
        val title = OcrRawLine(
            words = listOf(
                OcrWord(BoundingBox(360f, 190f, 425f, 214f), "Smart"),
                OcrWord(BoundingBox(432f, 190f, 540f, 214f), "Connections"),
            ),
        )
        val desc1 = OcrRawLine(
            words = listOf(
                OcrWord(BoundingBox(360f, 224f, 392f, 239f), "Find"),
                OcrWord(BoundingBox(397f, 224f, 445f, 239f), "related"),
                OcrWord(BoundingBox(450f, 224f, 490f, 239f), "notes"),
                OcrWord(BoundingBox(495f, 224f, 520f, 239f), "and"),
                OcrWord(BoundingBox(525f, 224f, 585f, 239f), "excerpts"),
            ),
        )
        val desc2 = OcrRawLine(
            words = listOf(
                OcrWord(BoundingBox(360f, 244f, 398f, 259f), "while"),
                OcrWord(BoundingBox(403f, 244f, 452f, 259f), "writing."),
                OcrWord(BoundingBox(458f, 244f, 490f, 259f), "Your"),
                OcrWord(BoundingBox(495f, 244f, 512f, 259f), "AI"),
                OcrWord(BoundingBox(518f, 244f, 542f, 259f), "link"),
                OcrWord(BoundingBox(547f, 244f, 608f, 259f), "building..."),
            ),
        )

        val blocks = OcrLayoutGrouper.groupLines(listOf(title, desc1, desc2))
        assertEquals(2, blocks.size)
        assertEquals("Smart Connections", blocks[0].text)
        assertEquals(1, blocks[0].lineCount)
        assertEquals("Find related notes and excerpts while writing. Your AI link building...", blocks[1].text)
        assertEquals(2, blocks[1].lineCount)
    }

    @Test
    fun keepsSidebarCounterItemsSeparate() {
        val lines = listOf(
            OcrRawLine(listOf(OcrWord(BoundingBox(220f, 200f, 310f, 214f), "Visualization"), OcrWord(BoundingBox(316f, 200f, 340f, 214f), "197"))),
            OcrRawLine(listOf(OcrWord(BoundingBox(220f, 222f, 255f, 236f), "Links"), OcrWord(BoundingBox(262f, 222f, 280f, 236f), "84"))),
            OcrRawLine(listOf(OcrWord(BoundingBox(220f, 244f, 295f, 258f), "Navigation"), OcrWord(BoundingBox(302f, 244f, 320f, 258f), "54"))),
        )

        val blocks = OcrLayoutGrouper.groupLines(lines)
        assertEquals(3, blocks.size)
        assertTrue(blocks.all { it.lineCount == 1 })
    }
}
