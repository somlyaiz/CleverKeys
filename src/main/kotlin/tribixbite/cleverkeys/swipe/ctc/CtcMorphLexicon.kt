package tribixbite.cleverkeys.swipe.ctc

import java.io.File
import java.text.Normalizer
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.round

/**
 * Lazily composed stem + suffix lexicon for agglutinative languages (Hungarian).
 *
 * Each node stands for one a–z key path and holds every partial morphological analysis of it
 * (subset construction). Homographs share one beam slot, and nodes are allocated only where
 * the CTC beam actually visits. Call [root] once per swipe to bound memory.
 */
class CtcMorphLexicon(private val morphology: CtcMorphology) {

    private class Partial(val text: String, val trie: KeyTrie, val flags: String?, val score: Double)

    private var nextId = 0

    fun root(): CtcLexiconNode {
        nextId = 0
        return Node(-1, 0, "", listOf(Partial("", morphology.stems, null, 0.0)))
    }

    private inner class Node(
        override val charIdx: Int,
        override val depth: Int,
        private val keyPath: String,
        reading: List<Partial>,
    ) : CtcLexiconNode {
        override val id: Int = nextId++
        private val partials = ArrayList(reading)
        override val surfaceForms: List<CtcMorphSurfaceForm>

        init {
            val words = HashMap<String, Double>()
            for (partial in reading) {
                for (morph in partial.trie.morphs) {
                    val text = partial.text + morph.form
                    val flags = partial.flags ?: morph.flags
                    val score = partial.score + morph.weight
                    if (morph.state in CtcMorphology.FINAL) {
                        val endScore = score - (morphology.endCosts[morph.state] ?: 0.0)
                        words.merge(text, CtcMorphology.appLogFreq(endScore, morphology.maxFreq), ::maxOf)
                    }
                    morphology.suffixTrie(morph.state, morph.harmony, flags)
                        ?.let { partials += Partial(text, it, flags, score) }
                }
            }
            surfaceForms = words.map { CtcMorphSurfaceForm(it.key, it.value) }
                .sortedWith(compareByDescending<CtcMorphSurfaceForm> { it.logFreq }.thenBy { it.word })
        }

        override val isWord: Boolean get() = surfaceForms.isNotEmpty()
        override val logFreq: Double get() = surfaceForms.firstOrNull()?.logFreq ?: 0.0
        override fun word(): String = keyPath

        private val children: List<Node> by lazy(LazyThreadSafetyMode.NONE) {
            val next = sortedMapOf<Char, MutableList<Partial>>()
            for (p in partials) {
                for ((key, child) in p.trie.children) {
                    next.getOrPut(key) { ArrayList() } += Partial(p.text, child, p.flags, p.score)
                }
            }
            next.map { (key, list) ->
                Node(CtcMorphology.ALPHABET.indexOf(key), depth + 1, keyPath + key, list)
            }
        }

        override val childCount: Int get() = children.size
        override fun childAt(index: Int): CtcLexiconNode = children[index]
    }
}

internal class MorphEntry(
    val form: String,
    val state: String,
    val harmony: Char,
    val flags: String,
    val weight: Double,
)

internal class KeyTrie {
    val children = sortedMapOf<Char, KeyTrie>()
    val morphs = ArrayList<MorphEntry>()

    fun insert(morph: MorphEntry) {
        val path = CtcMorphology.project(morph.form) ?: return
        path.fold(this) { node, c -> node.children.getOrPut(c) { KeyTrie() } }.morphs += morph
    }
}

/**
 * Compiled Hungarian morphotactic tables (`hu_stems.tsv`, `hu_suffixes.tsv`, optional `end_costs.tsv`).
 * Use one instance per decoder thread (suffix-trie cache is not synchronized).
 */
class CtcMorphology private constructor(
    internal val stems: KeyTrie,
    internal val maxFreq: Double,
    private val suffixes: Map<Pair<String, Char>, List<SuffixRow>>,
    internal val endCosts: Map<String, Double>,
) {
    internal class SuffixRow(val requires: String, val morph: MorphEntry)

    private val tries = HashMap<Triple<String, Char, String>, KeyTrie?>()

    internal fun suffixTrie(state: String, harmony: Char, flags: String): KeyTrie? =
        tries.getOrPut(Triple(state, harmony, flags)) {
            suffixes[state to harmony]?.filter { flagsOk(it.requires, flags) }
                ?.takeIf { it.isNotEmpty() }
                ?.let { rows -> KeyTrie().apply { rows.forEach { insert(it.morph) } } }
        }

    companion object {
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyz"
        internal val FINAL = setOf("NC", "NL", "NV", "AV", "KC", "KV", "PLU", "PP", "PI", "END")

        fun project(word: String): String? =
            Normalizer.normalize(word.lowercase(), Normalizer.Form.NFD)
                .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
                .takeIf { s -> s.isNotEmpty() && s.all { it in ALPHABET } }

        fun appByteFreq(rawScore: Double, maxFreq: Double): Int {
            val count = maxOf(1L, round(exp(rawScore)).toLong())
            val maxCount = maxOf(1L, round(maxFreq).toLong())
            val ratio = ln(count + 1.0) / ln(maxCount + 1.0)
            val f = 255 - floor((1.0 - ratio) * 255.0).toInt()
            return f.coerceIn(1, 255)
        }

        fun appLogFreq(rawScore: Double, maxFreq: Double): Double =
            ln(appByteFreq(rawScore, maxFreq).toDouble())

        private fun flagsOk(required: String, flags: String) = when {
            required == "-" -> true
            required.startsWith("!") -> required.drop(1) !in flags
            else -> required in flags
        }

        fun load(directory: File): CtcMorphology {
            val stemsLines = File(directory, "hu_stems.tsv").readLines()
            val suffixLines = File(directory, "hu_suffixes.tsv").readLines()
            val endCostFile = File(directory, "end_costs.tsv")
            val endCostLines = if (endCostFile.exists()) endCostFile.readLines() else emptyList()
            return fromLines(stemsLines, suffixLines, endCostLines)
        }

        fun fromLines(
            stemsLines: List<String>,
            suffixLines: List<String>,
            endCostLines: List<String> = emptyList(),
        ): CtcMorphology {
            fun rows(lines: List<String>) =
                lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { it.split('\t') }

            val stems = KeyTrie()
            var maxFreq = 1.0
            for (r in rows(stemsLines)) {
                if (r.size < 5) continue
                val f = r[4].toDouble()
                if (f > maxFreq) maxFreq = f
                stems.insert(MorphEntry(r[0], r[1], r[2].single(), r[3], ln(f)))
            }
            val suffixes = rows(suffixLines).filter { it.size >= 7 }.groupBy({ it[0] to it[1].single() }) { r ->
                SuffixRow(r[2], MorphEntry(r[3], r[4], r[5].single(), "", -r[6].toDouble()))
            }
            val endCosts = HashMap<String, Double>()
            for (r in rows(endCostLines)) {
                if (r.size >= 2 && !r[0].equals("state", ignoreCase = true)) {
                    r[1].toDoubleOrNull()?.let { endCosts[r[0]] = it }
                }
            }
            return CtcMorphology(stems, maxFreq, suffixes, endCosts)
        }
    }
}
