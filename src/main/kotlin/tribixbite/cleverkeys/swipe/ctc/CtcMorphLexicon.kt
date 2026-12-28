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
        private val partials: List<Partial>
        override val surfaceForms: List<CtcMorphSurfaceForm>

        init {
            val out = ArrayList<Partial>(reading.size)
            var words: HashMap<String, Double>? = null
            var seen: HashMap<KeyTrie, HashMap<String?, Int>>? = null

            fun addPartial(p: Partial) {
                val byTrie = seen ?: HashMap<KeyTrie, HashMap<String?, Int>>().also { seen = it }
                val byFlags = byTrie.getOrPut(p.trie) { HashMap(2) }
                val existingIdx = byFlags[p.flags]
                if (existingIdx == null) {
                    byFlags[p.flags] = out.size
                    out.add(p)
                } else if (p.score > out[existingIdx].score) {
                    out[existingIdx] = p
                }
            }

            for (partial in reading) {
                addPartial(partial)
                val morphs = partial.trie.morphs
                if (morphs.isEmpty()) continue
                for (i in 0 until morphs.size) {
                    val morph = morphs[i]
                    val text = partial.text + morph.form
                    val flags = partial.flags ?: morph.flags
                    val score = partial.score + morph.weight
                    if (morph.state in CtcMorphology.FINAL) {
                        val endScore = score - (morphology.endCosts[morph.state] ?: 0.0)
                        val lf = CtcMorphology.appLogFreq(endScore, morphology.maxFreq)
                        val w = words ?: HashMap<String, Double>(2).also { words = it }
                        val prev = w[text]
                        if (prev == null || lf > prev) w[text] = lf
                    }
                    morphology.suffixTrie(morph.state, morph.harmony, flags)
                        ?.let { addPartial(Partial(text, it, flags, score)) }
                }
            }
            partials = out
            surfaceForms = words?.let { w ->
                if (w.size == 1) {
                    val e = w.entries.first()
                    listOf(CtcMorphSurfaceForm(e.key, e.value))
                } else {
                    w.map { CtcMorphSurfaceForm(it.key, it.value) }
                        .sortedWith(compareByDescending<CtcMorphSurfaceForm> { it.logFreq }.thenBy { it.word })
                }
            } ?: emptyList()
        }

        override val isWord: Boolean get() = surfaceForms.isNotEmpty()
        override val logFreq: Double get() = surfaceForms.firstOrNull()?.logFreq ?: 0.0
        override fun word(): String = keyPath

        private var childKeys: IntArray? = null
        private var childPartials: Array<ArrayList<Partial>>? = null
        private var childNodes: Array<Node?>? = null

        private fun ensureChildren() {
            if (childKeys != null) return
            val buckets = arrayOfNulls<ArrayList<Partial>>(26)
            var count = 0
            for (i in 0 until partials.size) {
                val p = partials[i]
                val trieChildren = p.trie.children
                val active = p.trie.activeIndices
                for (j in 0 until active.size) {
                    val c = active[j]
                    val child = trieChildren[c] ?: continue
                    var list = buckets[c]
                    if (list == null) {
                        list = ArrayList(2)
                        buckets[c] = list
                        count++
                    }
                    list.add(Partial(p.text, child, p.flags, p.score))
                }
            }
            val keys = IntArray(count)
            val lists = ArrayList<ArrayList<Partial>>(count)
            var k = 0
            for (c in 0 until 26) {
                val list = buckets[c] ?: continue
                keys[k++] = c
                lists.add(list)
            }
            childKeys = keys
            childPartials = lists.toTypedArray()
            childNodes = arrayOfNulls(count)
        }

        override val childCount: Int
            get() {
                ensureChildren()
                return childKeys!!.size
            }

        override fun childCharIdx(index: Int): Int {
            ensureChildren()
            return childKeys!![index]
        }

        override fun childAt(index: Int): CtcLexiconNode {
            ensureChildren()
            val nodes = childNodes!!
            var n = nodes[index]
            if (n == null) {
                val c = childKeys!![index]
                n = Node(c, depth + 1, keyPath + CtcMorphology.ALPHABET[c], childPartials!![index])
                nodes[index] = n
            }
            return n
        }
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
    val children = arrayOfNulls<KeyTrie>(26)
    var activeIndices = IntArray(0)
        private set
    val morphs = ArrayList<MorphEntry>()

    fun insert(morph: MorphEntry) {
        val path = CtcMorphology.project(morph.form) ?: return
        var node = this
        for (i in 0 until path.length) {
            val c = path[i] - 'a'
            var next = node.children[c]
            if (next == null) {
                next = KeyTrie()
                node.children[c] = next
                val prev = node.activeIndices
                val updated = prev.copyOf(prev.size + 1)
                updated[prev.size] = c
                node.activeIndices = updated
            }
            node = next
        }
        node.morphs += morph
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
        const val DEFAULT_SUFFIX_SCALE = 0.5
        internal val FINAL = setOf("NC", "NL", "NV", "AV", "KC", "KV", "PLU", "PP", "PI", "VC", "VP", "END")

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

        fun load(directory: File, suffixScale: Double = DEFAULT_SUFFIX_SCALE): CtcMorphology {
            val stemsLines = File(directory, "hu_stems.tsv").readLines()
            val suffixLines = File(directory, "hu_suffixes.tsv").readLines()
            val endCostFile = File(directory, "end_costs.tsv")
            val endCostLines = if (endCostFile.exists()) endCostFile.readLines() else emptyList()
            return fromLines(stemsLines, suffixLines, endCostLines, suffixScale)
        }

        fun fromLines(
            stemsLines: List<String>,
            suffixLines: List<String>,
            endCostLines: List<String> = emptyList(),
            suffixScale: Double = DEFAULT_SUFFIX_SCALE,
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
                SuffixRow(r[2], MorphEntry(r[3], r[4], r[5].single(), "", -r[6].toDouble() * suffixScale))
            }
            val endCosts = HashMap<String, Double>()
            for (r in rows(endCostLines)) {
                if (r.size >= 2 && !r[0].equals("state", ignoreCase = true)) {
                    r[1].toDoubleOrNull()?.let { endCosts[r[0]] = it * suffixScale }
                }
            }
            return CtcMorphology(stems, maxFreq, suffixes, endCosts)
        }
    }
}
