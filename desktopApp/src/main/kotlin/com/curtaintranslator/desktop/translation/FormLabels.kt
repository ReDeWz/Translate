package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.capture.OcrTextBlock
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/** A small form vocabulary, NOT a general dictionary. Resolve by block, never cache as prose. */
internal object FormLabels {
    private val langs = listOf("es", "en", "fr")
    private val labels = listOf(
        listOf("Ordenar por", "Sort by", "Trier par"), listOf("Por fecha", "By date", "Par date"),
        listOf("Filtrar", "Filter", "Filtrer"), listOf("Aleatorio", "Random", "Aléatoire"),
        listOf("Orden", "Order", "Ordre"), listOf("Ascendente", "Ascending", "Croissant"),
        listOf("Descendente", "Descending", "Décroissant"), listOf("Estado", "Status", "Statut"),
        listOf("Ninguno", "None", "Aucun"), listOf("Género", "Genre", "Genre"),
        listOf("Sin género", "No genre", "Sans genre"), listOf("Tipo", "Type", "Type"),
        listOf("Sin tipo", "No type", "Sans type"), listOf("Categoría", "Category", "Catégorie"),
        listOf("Sin categoría", "No category", "Sans catégorie"), listOf("Año", "Year", "Année"),
        listOf("Sin año", "No year", "Sans année"), listOf("Temporada", "Season", "Saison"),
        listOf("Sin temporada", "No season", "Sans saison"), listOf("Sin letra", "No letter", "Sans lettre"),
        listOf("Datos demográficos", "Demographics", "Données démographiques")
    )
    private val accents = Regex("\\p{M}+")
    private fun key(s: String) = Normalizer.normalize(s.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(accents, "")
    private val tables = langs.indices.map { i -> labels.associateBy { key(it[i]) } }
    // Sorting controls reliably distinguish a form from labels that might be dialogue or titles.
    private val anchors = labels.take(4).map { it.first() }.toSet()

    fun resolve(blocks: List<OcrTextBlock>, source: String, target: String): Map<OcrTextBlock, String> {
        val src = langs.indexOf(source); val dst = langs.indexOf(target)
        if (src < 0 || dst < 0 || src == dst) return emptyMap()
        val candidates = blocks.filter { it.lineCount == 1 && it.text.length <= 32 }.mapNotNull { b ->
            val term = key(b.text)
            // Narrow English-OCR substitutions in Spanish filter lists, never in free text.
            val alias = if (source == "es") when (term) {
                "aho" -> "ano"; "sin aho" -> "sin ano"; "descendiente" -> "descendente"; else -> term
            } else term
            tables[src][alias]?.let { b to it }
        }
        val result = mutableMapOf<OcrTextBlock,String>()
        for ((block, term) in candidates) {
            val h = block.averageLineHeightPx.coerceIn(8f, 32f)
            val neighbors = candidates.filter { (other, _) ->
                abs(other.bounds.centerY-block.bounds.centerY) <= h*10 &&
                    abs(other.bounds.left-block.bounds.left) <= h*100
            }.map { it.second.first() }.toSet()
            if (neighbors.size >= 4 && neighbors.any { it in anchors }) {
                val translated = term[dst]
                result[block] = if (block.text.any(Char::isLetter) && block.text == block.text.uppercase(Locale.ROOT))
                    translated.uppercase(Locale.ROOT) else translated
            }
        }
        return result
    }
}
