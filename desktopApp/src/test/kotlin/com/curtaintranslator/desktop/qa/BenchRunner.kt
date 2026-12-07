package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.OcrWord
import com.curtaintranslator.desktop.capture.WindowsOcrEngine
import com.curtaintranslator.desktop.capture.ocrFixtureFrame
import com.curtaintranslator.desktop.overlay.FontFamilyVote
import com.curtaintranslator.desktop.overlay.TypographyWarmup
import com.curtaintranslator.desktop.overlay.awaitFamily
import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import kotlinx.coroutines.runBlocking
import java.io.File
import java.text.Normalizer
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.ceil

private const val WARMUP_FRAMES = 5

/** Positional arguments: [output-directory] [seed] [fixed-scale]. A fixed scale (1.0, 1.5 or 2.0) replaces
 * the adaptive choice, e.g. 1.5 reproduces the pre-v3 policy for a same-session reference. Windows OCR
 * only; no provider or desktop capture. */
fun main(args: Array<String>) {
    require(args.size <= 3) { "benchReading [output-directory] [seed] [fixed-scale]" }
    val root = File(System.getProperty("curtain.bench.root", "build/bench"))
    val output = args.firstOrNull()?.let(::File) ?: File(root, Instant.now().toString().replace(':', '-'))
    val seed = args.getOrNull(1)?.toLong() ?: BenchCorpus.DEFAULT_SEED
    check(Win32OverlayBridge.isWindows()) { "benchReading requires the Windows OCR helper" }
    val fixedScale = args.getOrNull(2)?.toDouble()
    runBlocking { runBench(output, seed, fixedScale) }
}

private suspend fun runBench(output: File, seed: Long, fixedScale: Double?) {
    val families = BenchCorpus.installedFamilies
    check(families.isNotEmpty()) { "No benchmark fonts installed" }
    check(output.isDirectory || output.mkdirs()) { "Cannot create benchmark output directory: $output" }
    val total = FrameStats()
    val byFamily = linkedMapOf<String, WordStats>()
    val byBackground = linkedMapOf<String, WordStats>()
    val byFamilyAndBackground = linkedMapOf<String, MutableMap<String, WordStats>>()
    val bySize = linkedMapOf<String, WordStats>()
    val stageStats = linkedMapOf<String, MutableList<Double>>()
    val stagesByDy = linkedMapOf<Int, MutableMap<String, MutableList<Double>>>()
    val layouts = linkedMapOf<String, LayoutStats>()
    val activeLanguages = linkedMapOf<String, MutableSet<String>>()
    var availableLanguages = emptyList<String>()
    var frameCount = 0
    // Like a reading session: the glyph warm-up starts with the run and overlaps the OCR warm-up frames.
    val votes = VoteStats(TypographyWarmup.start())

    File(output, "frames.csv").bufferedWriter().use { csv ->
        csv.appendLine("page,frame,seed,widthPx,heightPx,dpi,background,requestedLanguage,activeLanguage," +
            "scrollOffsetPx,dyPx,revealedTopPx,imageSha256,ocrMode,packMs,receiveMs,convertMs,scaleMs,recognizeMs,totalMs," +
            "expected,recognized,matched,recall,precision,meanBoxErrorPx,maxEdgeErrorPx,boxesWithin2Px,clippedExpected," +
            "typographyDetected,familyAccuracy,styleAccuracy,meanSizeErrorPx,meanIou,layout,baseScale,regions,regionMs")
        WindowsOcrEngine().use { engine ->
            val pages = BenchCorpus.pages.withIndex().groupBy { it.value.language }
            for ((language, cases) in pages) {
                for ((caseIndex, case) in cases.withIndex()) {
                    val (pageIndex, page) = case
                    val pageSeed = seed + pageIndex
                    val document = BenchCorpus.render(page, pageSeed, families)
                    val scale = 1f / page.dpi
                    val voter = FontFamilyVote() // one page document: its scroll steps continue or restyle it
                    var offset = 0
                    for ((stepIndex, dy) in BenchCorpus.scrollSteps.withIndex()) {
                        offset += dy
                        val view = document.viewport(offset, dy)
                        val frame = ocrFixtureFrame(view.image, scaleX = scale, scaleY = scale)
                        if (caseIndex == 0 && stepIndex == 0) {
                            repeat(WARMUP_FRAMES) { engine.recognizeFrame(frame, language) }
                            availableLanguages = engine.availableLanguages
                            if (!engine.activeLanguage.substringBefore('-').equals(language, ignoreCase = true)) {
                                println("OCR language fallback: requested=$language active=${engine.activeLanguage}")
                            }
                        }
                        val start = System.nanoTime()
                        val (result, timing) = engine.recognizeFrameMeasured(frame, language, fixedScale = fixedScale)
                        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
                        val active = engine.activeLanguage
                        activeLanguages.getOrPut(language) { linkedSetOf() }.add(active)
                        val times = linkedMapOf(
                            "pack" to timing.packMs,
                            "receive" to timing.receiveMs,
                            "convert" to timing.convertMs,
                            "scale" to timing.scaleMs,
                            "recognize" to timing.recognizeMs,
                            "total" to elapsedMs,
                        )
                        val layoutStats = layouts.getOrPut(page.layout.name.lowercase(Locale.ROOT)) { LayoutStats() }
                        layoutStats.frame(elapsedMs, timing.scale, timing.regions)
                        val scrollStages = stagesByDy.getOrPut(dy) { linkedMapOf() }
                        for ((stage, duration) in times) {
                            stageStats.getOrPut(stage) { mutableListOf() }.add(duration)
                            scrollStages.getOrPut(stage) { mutableListOf() }.add(duration)
                        }

                        // The production page vote on this frame's OCR blocks, awaited to its final family.
                        // Outside OCR timing, and the per-word typography below never uses it.
                        val voteStart = System.nanoTime()
                        val typography = voter.forPage(frame.image, result.blocks, frame.captureToLogicalX,
                            frame.captureToLogicalY)
                        val forPageNs = System.nanoTime() - voteStart
                        votes.frame(typography.family, forPageNs, typography.family.awaitFamily(),
                            System.nanoTime() - voteStart)

                        val quality = scoreOcr(view, result.blocks.flatMap { it.lines.flatten() }, scale)
                        val local = FrameStats()
                        val background = page.background.name.lowercase(Locale.ROOT)
                        val bgStats = byBackground.getOrPut(background) { WordStats() }
                        local.record(quality, view.clipped.size)
                        total.record(quality, view.clipped.size)
                        // Never include comparison, font synthesis, hashing or disk output in OCR timing.
                        for (word in view.words) {
                            val detected = TypographyRoundTrip.score(view, word)
                            val matched = word.id in quality.matches
                            local.words.record(matched, detected)
                            total.words.record(matched, detected)
                            byFamily.getOrPut(word.family) { WordStats() }.record(matched, detected)
                            bySize.getOrPut(sizeBucket(word.pixelSize)) { WordStats() }.record(matched, detected)
                            layoutStats.word(sizeBucket(word.pixelSize), matched, detected)
                            bgStats.record(matched, detected)
                            byFamilyAndBackground.getOrPut(word.family) { linkedMapOf() }
                                .getOrPut(background) { WordStats() }.record(matched, detected)
                        }
                        val fields = listOf(pageIndex, stepIndex, pageSeed, page.width, page.height, page.dpi,
                            background, language, active, offset, dy, view.revealedTop, benchImageHash(view.image),
                            result.mode) + times.values + local.csv() +
                            listOf(page.layout.name.lowercase(Locale.ROOT), timing.scale, timing.regions, timing.regionMs)
                        csv.appendLine(fields.joinToString(",", transform = ::csvField))
                        frameCount++
                    }
                    println("benchReading pageId=$pageIndex frames=$frameCount/${BenchCorpus.pages.size * BenchCorpus.scrollSteps.size}")
                }
            }
        }
    }

    val summary = linkedMapOf(
        "schema" to 1,
        "seed" to seed,
        "fixedScale" to fixedScale,
        "pageCount" to BenchCorpus.pages.size,
        "frameCount" to frameCount,
        "warmupFramesPerLanguage" to WARMUP_FRAMES,
        "javaVersion" to System.getProperty("java.runtime.version"),
        "osVersion" to System.getProperty("os.version"),
        "installedOcrLanguages" to availableLanguages,
        "activeOcrLanguagesByRequest" to activeLanguages,
        "families" to families,
        "scrollStepsPx" to BenchCorpus.scrollSteps,
        "ocrMatching" to "case/punctuation normalized, one-to-one by box overlap; clipped boundary words excluded",
        "boxError" to "mean absolute edge displacement in capture pixels, on matches only",
        "typographyMode" to "single-word app paint path, no page-family override; rejected words score zero IoU",
        "stages" to stageSummary(stageStats),
        "stagesByDyPx" to stagesByDy.mapKeys { it.key.toString() }.mapValues { stageSummary(it.value) },
        "ocr" to total.ocr(),
        "typography" to total.words.typography(),
        "byFamily" to byFamily.toSortedMap().mapValues { it.value.summary() },
        "byBackground" to byBackground.toSortedMap().mapValues { it.value.summary() },
        "byFamilyAndBackground" to byFamilyAndBackground.toSortedMap().mapValues { (_, backgrounds) ->
            backgrounds.toSortedMap().mapValues { it.value.summary() }
        },
        "bySizeBucketPx" to bySize.toSortedMap().mapValues { it.value.summary() },
        "byLayout" to layouts.mapValues { it.value.summary() },
        "pageVote" to votes.summary(),
    )
    File(output, "summary.json").writeText(benchJson(summary) + "\n")
    check(total.words.matched > 0) { "OCR matched no corpus words; check the helper and installed language packs" }
    println("benchReading output=${output.absolutePath} network=off")
}

private fun sizeBucket(px: Float) = when {
    px < 11 -> "9-<11"
    px < 16 -> "11-<16"
    px < 24 -> "16-<24"
    px < 32 -> "24-<32"
    px < 41 -> "32-<41"
    else -> "41-60"
}

private fun stageSummary(stages: Map<String, List<Double>>) = stages.mapValues { (_, values) ->
    val sorted = values.sorted()
    mapOf("count" to sorted.size, "p50Ms" to nearestRank(sorted, 0.50), "p95Ms" to nearestRank(sorted, 0.95))
}

private fun nearestRank(sorted: List<Double>, quantile: Double): Double? =
    sorted.getOrNull(ceil(sorted.size * quantile).toInt() - 1)

private fun ratio(numerator: Int, denominator: Int) =
    if (denominator == 0) null else numerator.toDouble() / denominator

private fun mean(sum: Double, count: Int) = if (count == 0) null else sum / count

/** The production page font vote per frame: time on the recognition path and until its family is known. */
private class VoteStats(private val warmup: CompletableFuture<Int>) {
    private val warmupStartNs = System.nanoTime()
    @Volatile private var warmupEndNs = 0L
    private var seen: Lazy<String>? = null
    private var votes = 0
    private var warmupDoneAtFirstVote: Boolean? = null
    private var firstSettleMs: Double? = null
    private val forPage = mutableListOf<Double>()
    private val settle = mutableListOf<Double>()
    private val families = sortedMapOf<String, Int>()

    init { warmup.whenComplete { _, _ -> warmupEndNs = System.nanoTime() } }

    fun frame(vote: Lazy<String>, forPageNs: Long, family: String, settleNs: Long) {
        forPage += forPageNs / 1e6
        families.merge(family, 1, Int::plus)
        if (vote === seen) return
        seen = vote
        votes++
        settle += settleNs / 1e6
        if (warmupDoneAtFirstVote == null) {
            warmupDoneAtFirstVote = warmup.isDone
            firstSettleMs = settleNs / 1e6
        }
    }

    fun summary() = linkedMapOf(
        "mode" to "production FontFamilyVote per page document, background vote awaited per frame; " +
            "not used by the per-word typography scores",
        "warmupMasks" to warmup.getNow(null),
        "warmupMs" to warmupEndNs.takeIf { it != 0L }?.let { (it - warmupStartNs) / 1e6 },
        "warmupDoneAtFirstVote" to warmupDoneAtFirstVote,
        "votes" to votes,
        "firstVoteSettleMs" to firstSettleMs,
        "forPageMs" to percentiles(forPage),
        "settleMsPerVote" to percentiles(settle),
        "familyFrames" to families,
    )

    private fun percentiles(values: List<Double>): Map<String, Any?> {
        val sorted = values.sorted()
        return mapOf("count" to sorted.size, "p50Ms" to nearestRank(sorted, 0.50),
            "p95Ms" to nearestRank(sorted, 0.95), "maxMs" to sorted.lastOrNull())
    }
}

/** Per page layout: recall by size bucket, total time, base scale per frame, upscaled regions per frame. */
private class LayoutStats {
    private val words = WordStats()
    private val bySize = linkedMapOf<String, WordStats>()
    private val totals = mutableListOf<Double>()
    private val scales = sortedMapOf<String, Int>()
    private val regions = mutableListOf<Double>()

    fun frame(totalMs: Double, scale: Double, regionCount: Int) {
        totals += totalMs
        scales.merge(scale.toString(), 1, Int::plus)
        regions += regionCount.toDouble()
    }

    fun word(bucket: String, matched: Boolean, font: TypographyScore) {
        words.record(matched, font)
        bySize.getOrPut(bucket) { WordStats() }.record(matched, font)
    }

    fun summary() = linkedMapOf(
        "frames" to totals.size,
        "recall" to words.recall,
        "bySizeBucketPx" to bySize.toSortedMap().mapValues { mapOf("expected" to it.value.expected,
            "matched" to it.value.matched, "recall" to it.value.recall) },
        "total" to stageSummary(mapOf("total" to totals)).getValue("total"),
        "baseScaleFrames" to scales,
        "upscaledRegionsPerFrame" to stageSummary(mapOf("regions" to regions)).getValue("regions") +
            mapOf("mean" to regions.average().takeIf { regions.isNotEmpty() }, "max" to regions.maxOrNull()),
    )
}

private class WordStats {
    var expected = 0
        private set
    var matched = 0
        private set
    private var detected = 0
    private var family = 0
    private var style = 0
    private var sizeError = 0.0
    private var iou = 0.0

    fun record(found: Boolean, font: TypographyScore) {
        expected++
        if (found) matched++
        if (font.familyCorrect) family++
        if (font.styleCorrect) style++
        font.sizeErrorPx?.let { detected++; sizeError += it }
        iou += font.iou
    }

    val recall get() = ratio(matched, expected)

    fun typography() = linkedMapOf(
        "detected" to detected,
        "rejected" to (expected - detected),
        "familyAccuracy" to ratio(family, expected),
        "styleAccuracy" to ratio(style, expected),
        "meanSizeErrorPx" to mean(sizeError, detected),
        "meanIou" to mean(iou, expected),
    )

    fun summary() = mapOf("expected" to expected, "matched" to matched, "recall" to recall,
        "typography" to typography())
}

private class FrameStats {
    val words = WordStats()
    private var recognized = 0
    private var clippedExpected = 0
    private var within2Px = 0
    private var maxEdgeError = 0.0
    private val boxErrors = mutableListOf<Double>()

    fun record(quality: OcrQuality, clipped: Int) {
        recognized += quality.recognized
        clippedExpected += clipped
        for (error in quality.matches.values) {
            boxErrors.add(error.meanPx)
            maxEdgeError = maxOf(maxEdgeError, error.maxPx)
            if (error.maxPx <= 2.001) within2Px++ // Allow float roundoff when undoing the DPI transform.
        }
    }

    private fun ocrFields() = linkedMapOf(
        "expected" to words.expected,
        "recognized" to recognized,
        "matched" to words.matched,
        "recall" to words.recall,
        "precision" to ratio(words.matched, recognized),
        "meanBoxErrorPx" to mean(boxErrors.sum(), boxErrors.size),
        "maxEdgeErrorPx" to maxEdgeError.takeIf { boxErrors.isNotEmpty() },
        "boxesWithin2Px" to within2Px,
        "clippedExpected" to clippedExpected,
    )

    fun ocr(): Map<String, Any?> {
        val sorted = boxErrors.sorted()
        return ocrFields() + mapOf("boxErrorP50Px" to nearestRank(sorted, 0.50),
            "boxErrorP95Px" to nearestRank(sorted, 0.95))
    }

    fun csv(): List<Any?> = ocrFields().values + words.typography().filterKeys { it != "rejected" }.values
}

internal data class BoxError(val meanPx: Double, val maxPx: Double)
internal data class OcrQuality(val matches: Map<Int, BoxError>, val recognized: Int)

internal fun scoreOcr(view: BenchViewport, words: List<OcrWord>, captureToLogicalScale: Float): OcrQuality {
    val expectedByText = view.words.groupBy { normalized(it.text) }
    val detections = words.mapNotNull { word ->
        val key = normalized(word.text)
        if (key.isEmpty()) return@mapNotNull null
        val b = word.bounds
        Detection(key, b.left / captureToLogicalScale.toDouble(), b.top / captureToLogicalScale.toDouble(),
            b.right / captureToLogicalScale.toDouble(), b.bottom / captureToLogicalScale.toDouble())
    }
    val candidates = buildList {
        for ((i, got) in detections.withIndex()) for (word in expectedByText[got.text].orEmpty()) {
            val want = word.box
            val iw = minOf(got.right, want.right.toDouble()) - maxOf(got.left, want.x.toDouble())
            val ih = minOf(got.bottom, want.bottom.toDouble()) - maxOf(got.top, want.y.toDouble())
            if (iw <= 0 || ih <= 0) continue
            val intersection = iw * ih
            val union = got.area + want.width * want.height - intersection
            val edges = listOf(abs(got.left - want.x), abs(got.top - want.y),
                abs(got.right - want.right), abs(got.bottom - want.bottom))
            add(Candidate(i, word.id, intersection / union, BoxError(edges.average(), edges.max())))
        }
    }
    // Prefer spatially closest occurrences. Neither a duplicate detection nor a distant
    // instance of the same text can fill in for a missed word.
    val used = BooleanArray(detections.size)
    val matches = linkedMapOf<Int, BoxError>()
    for (match in candidates.sortedWith(compareByDescending<Candidate> { it.iou }.thenBy { it.error.meanPx })) {
        if (used[match.detection] || match.wordId in matches) continue
        used[match.detection] = true
        matches[match.wordId] = match.error
    }
    val recognized = detections.indices.count { i ->
        used[i] || view.clipped.none { detections[i].centerIn(it) }
    }
    return OcrQuality(matches, recognized)
}

private data class Candidate(val detection: Int, val wordId: Int, val iou: Double, val error: BoxError)
private data class Detection(val text: String, val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val area get() = (right - left) * (bottom - top)
    fun centerIn(box: BenchBox): Boolean {
        val x = (left + right) / 2
        val y = (top + bottom) / 2
        return x >= box.x - 2 && x < box.right + 2 && y >= box.y - 2 && y < box.bottom + 2
    }
}

private val ignoredPunctuation = Regex("[\\p{P}\\p{Z}\\s]+")
private fun normalized(text: String) =
    Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFC).replace(ignoredPunctuation, "")

private fun csvField(value: Any?): String {
    val s = value?.toString().orEmpty()
    return if (s.any { it in ",\"\r\n" }) "\"${s.replace("\"", "\"\"")}\"" else s
}

private fun benchJson(value: Any?, indent: String = ""): String = when (value) {
    null -> "null"
    is Boolean -> value.toString()
    is Number -> if (value is Double && !value.isFinite()) "null" else value.toString()
    is String -> SimpleJson.quote(value)
    is Map<*, *> -> {
        val child = "$indent  "
        if (value.isEmpty()) "{}" else value.entries.joinToString(",\n", "{\n", "\n$indent}") {
            "$child${SimpleJson.quote(it.key.toString())}: ${benchJson(it.value, child)}"
        }
    }
    is Iterable<*> -> value.joinToString(", ", "[", "]") { benchJson(it, indent) }
    else -> error("Unsupported benchmark JSON value: ${value::class.simpleName}")
}
