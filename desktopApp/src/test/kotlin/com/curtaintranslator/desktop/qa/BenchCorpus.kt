package com.curtaintranslator.desktop.qa

import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.font.TextLayout
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.random.Random

internal enum class BenchBackground { LIGHT, DARK, GRADIENT, NOISE, BLOCKS }

/** PAGE: two columns of prose rows, 11-40 px. READING_UI: a feed of posts, 13-16 px reading text
 * between tiny 9-10 px UI labels (author, timestamp, counters, buttons). */
internal enum class BenchLayout { PAGE, READING_UI }

internal data class BenchPage(
    val width: Int,
    val height: Int,
    val dpi: Float,
    val language: String,
    val background: BenchBackground,
    val layout: BenchLayout = BenchLayout.PAGE,
)

internal data class BenchBox(val x: Int, val y: Int, val width: Int, val height: Int) {
    constructor(rect: Rectangle) : this(rect.x, rect.y, rect.width, rect.height)
    val right get() = x + width
    val bottom get() = y + height
}

internal data class BenchWord(
    val id: Int,
    val text: String,
    val box: BenchBox,
    val family: String,
    val style: Int,
    val logicalSize: Int,
    val pixelSize: Float,
    val ink: Int,
    val paper: Int,
)

internal data class BenchViewport(
    val image: BufferedImage,
    val paper: BufferedImage,
    val words: List<BenchWord>,
    val clipped: List<BenchBox>,
    val offset: Int,
    val dy: Int,
) {
    val revealedTop get() = image.height - dy
}

internal class BenchDocument(
    private val page: BenchPage,
    val image: BufferedImage,
    private val paper: BufferedImage,
    private val words: List<BenchWord>,
) {
    fun viewport(offset: Int = 0, dy: Int = 0): BenchViewport {
        require(offset in 0..image.height - page.height && dy in 0..minOf(offset, page.height))
        fun window(src: BufferedImage): BufferedImage = BufferedImage(page.width, page.height, src.type).also {
            // A standalone raster follows the same transport path as a full screen capture.
            src.rgbData.copyInto(it.rgbData, startIndex = offset * page.width,
                endIndex = (offset + page.height) * page.width)
        }
        val visible = mutableListOf<BenchWord>()
        val clipped = mutableListOf<BenchBox>()
        for (word in words) {
            val r = word.box.copy(y = word.box.y - offset)
            if (r.bottom <= 0 || r.y >= page.height) continue
            if (r.y >= 0 && r.bottom <= page.height) {
                visible += word.copy(box = r)
            } else {
                val top = maxOf(0, r.y)
                clipped += r.copy(y = top, height = minOf(page.height, r.bottom) - top)
            }
        }
        return BenchViewport(window(image), window(paper), visible, clipped, offset, dy)
    }
}

internal object BenchCorpus {
    const val DEFAULT_SEED = 20261203L
    val scrollSteps = listOf(0, 40, 120, 300)
    private val requestedFamilies = listOf(
        "Segoe UI", "Segoe UI Variable", "Arial", "Arial Narrow", "Calibri", "Cambria", "Georgia",
        "Times New Roman", "Verdana", "Tahoma", "Trebuchet MS", "Consolas", "Courier New", "Comic Sans MS", "Impact",
    )
    val installedFamilies: List<String> by lazy {
        requestedFamilies.map { Font(it, Font.PLAIN, 12).getFamily(Locale.ROOT) }
            .filterNot { it.equals(Font.DIALOG, ignoreCase = true) }.distinct()
    }

    val pages: List<BenchPage> = buildList {
        for ((resolution, size) in listOf(2560 to 1440, 1920 to 1080).withIndex()) {
            for ((scale, dpi) in listOf(1f, 1.25f, 1.5f).withIndex()) {
                for (background in BenchBackground.entries) {
                    val language = if ((resolution + scale + background.ordinal) % 2 == 0) "en" else "es"
                    add(BenchPage(size.first, size.second, dpi, language, background))
                }
            }
        }
        // Appended, so every earlier page keeps its index and therefore its seed.
        for (language in listOf("es", "en")) for (background in listOf(BenchBackground.LIGHT, BenchBackground.DARK)) {
            add(BenchPage(2560, 1440, 1f, language, background, BenchLayout.READING_UI))
        }
    }

    fun render(page: BenchPage, seed: Long, families: List<String> = installedFamilies): BenchDocument {
        require(families.isNotEmpty()) { "None of the Windows benchmark families resolved to an installed font" }
        val random = Random(seed)
        val height = page.height + scrollSteps.sum()
        val paper = BufferedImage(page.width, height, BufferedImage.TYPE_INT_RGB)
        val base = random.nextInt(8)
        val phase = random.nextInt()
        val palette = listOf(0xdac7af, 0xb9d8d1, 0xd9c8df, 0xe6d7b6, 0xbcd0e5, 0xb8c3a6)
        val rgb = paper.rgbData
        for (y in 0 until height) for (x in 0 until page.width) {
            rgb[y * page.width + x] = when (page.background) {
                BenchBackground.LIGHT -> shade(0xf6f2e7, -base)
                BenchBackground.DARK -> shade(0x1d2634, base)
                BenchBackground.GRADIENT -> shade(0xf9eedc, -84 * y / height - base)
                BenchBackground.NOISE -> {
                    val noise = (phase xor (x * 0x45d9f3b) xor (y * 0x119de1f3))
                    val mixed = (noise xor (noise ushr 16)) * 0x45d9f3b
                    shade(0xe4ddca, (mixed ushr 24) % 45 - 22)
                }
                BenchBackground.BLOCKS -> {
                    val col = (x + 71 * base) / 176
                    val row = (y + col * 37) / 103
                    val inset = (x % 79 in 10..42) && ((y + col * 37) % 103 in 18..59)
                    shade(palette[(col * 5 + row * 7 + base) % palette.size], if (inset) -35 else 0)
                }
            }
        }
        val image = BufferedImage(page.width, height, BufferedImage.TYPE_INT_RGB)
        rgb.copyInto(image.rgbData)
        val prose = if (page.language == "es") spanish else english
        val words = mutableListOf<BenchWord>()
        if (page.layout == BenchLayout.READING_UI) {
            drawReadingUi(page, image, paper, height, prose, random, families, words)
            return BenchDocument(page, image, paper, words)
        }
        val familyStart = random.nextInt(families.size)
        val sizeStart = random.nextInt(30)
        val styleStart = random.nextInt(styles.size)
        val g = image.createGraphics()
        try {
            configureBenchText(g)
            val frc = g.fontRenderContext
            val margin = (23 * page.dpi).roundToInt()
            val columnWidth = page.width / 2
            for (column in 0..1) {
                var token = random.nextInt(prose.size)
                var row = 0
                var top = margin
                val right = (column + 1) * columnWidth - margin
                while (top < height - margin) {
                    val index = row * 2 + column
                    val family = families[(familyStart + index) % families.size]
                    val style = styles[(styleStart + row + column) % styles.size]
                    val logicalSize = 11 + (sizeStart + index * 7) % 30
                    val font = Font(family, style, 12).deriveFont(logicalSize * page.dpi)
                    val metrics = font.getLineMetrics("Ágj", frc)
                    val baseline = top + ceil(metrics.ascent).toInt()
                    if (baseline + metrics.descent >= height - margin) break
                    val ink = if (page.background == BenchBackground.DARK) darkInks[index % darkInks.size]
                        else lightInks[index % lightInks.size]
                    g.color = Color(ink)
                    var x = column * columnWidth + margin
                    while (x < right) {
                        val text = prose[token]
                        val layout = TextLayout(text, font, frc)
                        val origin = x - minOf(0, layout.getPixelBounds(frc, 0f, baseline.toFloat()).x)
                        val box = BenchBox(layout.getPixelBounds(frc, origin.toFloat(), baseline.toFloat()))
                        if (box.right > right) {
                            // If a narrow test column cannot fit even one word, advance the prose.
                            if (x == column * columnWidth + margin) token = (token + 1) % prose.size
                            break
                        }
                        layout.draw(g, origin.toFloat(), baseline.toFloat())
                        words += BenchWord(words.size, text, box, font.getFamily(Locale.ROOT), style, logicalSize,
                            font.size2D, ink, paper.getRGB(box.x + box.width / 2, box.y + box.height / 2) and 0xffffff)
                        token = (token + 1) % prose.size
                        val gap = maxOf(4, (font.size2D * 0.30f).roundToInt())
                        x = maxOf(box.right, origin + ceil(layout.advance).toInt()) + gap
                    }
                    top = baseline + ceil(metrics.descent).toInt() + (7 * page.dpi).roundToInt()
                    row++
                }
            }
        } finally {
            g.dispose()
        }
        return BenchDocument(page, image, paper, words)
    }

    private fun drawReadingUi(page: BenchPage, image: BufferedImage, paper: BufferedImage, height: Int,
                              prose: List<String>, random: Random, families: List<String>, words: MutableList<BenchWord>) {
        val dark = page.background == BenchBackground.DARK
        val labels = if (page.language == "es") spanishLabels else englishLabels
        val authors = listOf("Lucía Pérez", "Andrés Gil", "Iris Moore", "Tom Hale", "Marta Ruiz", "Noah Kent")
        val g = image.createGraphics()
        try {
            configureBenchText(g)
            val frc = g.fontRenderContext
            // Draws tokens left to right from x; returns the x after the run, or -1 if it does not fit.
            fun run(tokens: List<String>, font: Font, x0: Int, baseline: Int, right: Int, ink: Int): Int {
                var x = x0
                val gap = maxOf(3, (font.size2D * 0.30f).roundToInt())
                val boxes = tokens.map { text ->
                    val layout = TextLayout(text, font, frc)
                    val origin = x - minOf(0, layout.getPixelBounds(frc, 0f, baseline.toFloat()).x)
                    val box = BenchBox(layout.getPixelBounds(frc, origin.toFloat(), baseline.toFloat()))
                    if (box.right > right) return -1
                    x = maxOf(box.right, origin + ceil(layout.advance).toInt()) + gap
                    Triple(layout, origin, box)
                }
                g.color = Color(ink)
                for ((i, entry) in boxes.withIndex()) {
                    val (layout, origin, box) = entry
                    layout.draw(g, origin.toFloat(), baseline.toFloat())
                    words += BenchWord(words.size, tokens[i], box, font.getFamily(Locale.ROOT), font.style,
                        font.size2D.roundToInt(), font.size2D, ink,
                        paper.getRGB(box.x + box.width / 2, box.y + box.height / 2) and 0xffffff)
                }
                return x
            }
            val margin = 40
            val columns = 3
            val columnWidth = page.width / columns
            var post = random.nextInt(families.size)
            var token = random.nextInt(prose.size)
            for (column in 0 until columns) {
                val left = column * columnWidth + margin
                val right = (column + 1) * columnWidth - margin
                var top = margin + random.nextInt(24)
                while (true) {
                    val family = families[post % families.size]
                    val readingPx = 13 + random.nextInt(4)
                    val labelPx = 9 + random.nextInt(2)
                    val reading = Font(family, Font.PLAIN, 12).deriveFont(readingPx.toFloat())
                    val label = Font(family, Font.PLAIN, 12).deriveFont(labelPx.toFloat())
                    val strong = Font(family, Font.BOLD, 12).deriveFont(labelPx.toFloat())
                    val readingLine = ceil(reading.getLineMetrics("Ágj", frc).run { ascent + descent }).toInt() + 5
                    val labelLine = ceil(label.getLineMetrics("Ágj", frc).run { ascent + descent }).toInt() + 4
                    val bodyLines = 2 + random.nextInt(4)
                    if (top + 2 * labelLine + bodyLines * readingLine + 20 >= height - margin) break
                    val muted = if (dark) 0xa9b4c2 else 0x5f6b7a
                    val ink = if (dark) darkInks[post % darkInks.size] else lightInks[post % lightInks.size]
                    fun labelBaseline() = top + ceil(label.getLineMetrics("Ágj", frc).ascent).toInt()
                    // Header: author and timestamp.
                    var x = run(authors[post % authors.size].split(' '), strong, left, labelBaseline(), right, ink)
                    val stamp = labels[random.nextInt(4)].split(' ')
                    if (x > 0) run(stamp, label, x + 18, labelBaseline(), right, muted)
                    top += labelLine + 3
                    // Body: wrapped prose at the reading size.
                    repeat(bodyLines) {
                        val baseline = top + ceil(reading.getLineMetrics("Ágj", frc).ascent).toInt()
                        var lineX = left
                        while (true) {
                            val next = run(listOf(prose[token]), reading, lineX, baseline, right, ink)
                            if (next < 0) break
                            lineX = next
                            token = (token + 1) % prose.size
                        }
                        top += readingLine
                    }
                    // Footer: three actions and counters, widely spaced like a toolbar.
                    top += 2
                    x = left
                    for (action in listOf(labels[4 + random.nextInt(3)], labels[7 + random.nextInt(3)],
                        labels[10 + random.nextInt(2)])) {
                        val counted = action.replace("#", (2 + random.nextInt(240)).toString())
                        val end = run(counted.split(' '), label, x, labelBaseline(), right, muted)
                        if (end < 0) break
                        x = end + 22
                    }
                    top += labelLine + 18 + random.nextInt(14)
                    post++
                }
            }
        } finally {
            g.dispose()
        }
    }

    private val spanishLabels = listOf("hace 2 h", "hace 15 min", "12:45", "ayer", "Responder", "Compartir",
        "Guardar", "# me gusta", "# respuestas", "# vistas", "Seguir", "Ver más")
    private val englishLabels = listOf("2h ago", "15 min ago", "12:45", "yesterday", "Reply", "Share",
        "Save", "# likes", "# replies", "# views", "Follow", "See more")

    private fun shade(rgb: Int, delta: Int): Int {
        fun channel(shift: Int) = (((rgb ushr shift and 255) + delta).coerceIn(0, 255)) shl shift
        return channel(16) or channel(8) or channel(0)
    }

    private val styles = listOf(Font.PLAIN, Font.BOLD, Font.ITALIC)
    private val lightInks = listOf(0x192737, 0x321f2e, 0x193145)
    private val darkInks = listOf(0xf4eee2, 0xe8f7ff, 0xffedce)
    private val english = """
        Before the harbour woke, Iris folded the tide chart and slipped it into her coat. The ferry had
        not arrived, but a little bell sounded behind the fish market. She followed the notes through
        the narrow lanes and found a baker lifting trays into his window. He offered her a roll still
        warm from the oven, then wondered aloud whether the rain would reach the island before noon.
        On the other side of the channel a boy counted the lights along the pier. He was building a
        cardboard lighthouse and needed a pattern for its shutters. Every time the water rose, the
        reflections shuffled like cards. He drew the nearest lamp from memory instead, leaving a small
        space in the corner for the gull that refused to stand still.
        The wind shifted just as the first boat appeared. Iris put away her chart and walked down the
        steps to help with the rope. For a moment nobody spoke. Then the baker came outside, brushing
        flour off his sleeves, and together they watched a ribbon of sunlight travel across the water.
    """.trim().split(Regex("\\s+"))
    private val spanish = """
        Antes de que abriera la biblioteca, Lucía cruzó la plaza con una caja de fotografías. Las hojas
        del plátano brillaban después de la lluvia y un perro dormía junto al quiosco. En la primera
        foto, su abuela llevaba un abrigo azul y sujetaba un ramo de margaritas. Detrás de ella se
        veía la fachada del cine, todavía sin el reloj al que ahora daban cuerda los jueves.
        Al otro lado de la plaza, Andrés reparaba su bicicleta. Había dejado los tornillos en un plato
        de cerámica para que no rodaran entre las piedras. Una niña le preguntó si aquella campana
        era de plata. Él sonrió, la hizo sonar dos veces y le enseñó la pequeña marca que había
        grabado con un punzón cuando aprendió a trabajar el metal.
        Cuando por fin salió el sol, la bibliotecaria abrió las ventanas. Lucía extendió las fotos
        sobre una mesa y contó cómo había cambiado el barrio. La niña dibujó el cine antiguo en su
        cuaderno, pero añadió un jardín en la azotea: allí podrían reunirse todos los vecinos.
    """.trim().split(Regex("\\s+"))
}

internal fun configureBenchText(g: Graphics2D) {
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
}

private val BufferedImage.rgbData get() = (raster.dataBuffer as DataBufferInt).data

internal fun benchImageHash(image: BufferedImage): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val row = IntArray(image.width)
    val bytes = ByteBuffer.allocate(image.width * Int.SIZE_BYTES)
    for (y in 0 until image.height) {
        image.getRGB(0, y, image.width, 1, row, 0, image.width)
        bytes.clear()
        for (pixel in row) bytes.putInt(pixel)
        digest.update(bytes.array())
    }
    return HexFormat.of().formatHex(digest.digest())
}
