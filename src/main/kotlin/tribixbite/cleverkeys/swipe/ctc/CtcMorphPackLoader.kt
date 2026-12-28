package tribixbite.cleverkeys.swipe.ctc

import java.io.File

/**
 * Loads and caches [CtcMorphLexicon] instances from installed language-pack directories
 * (`files/langpacks/<code>/`).
 *
 * A pack enables morphological decoding when both `hu_stems.tsv` and `hu_suffixes.tsv` exist
 * in its install directory (`end_costs.tsv` is optional). Intended for single-threaded use on
 * the CTC decode worker thread.
 */
class CtcMorphPackLoader(private val filesDir: File) {

    companion object {
        const val STEMS_FILE = "hu_stems.tsv"
        const val SUFFIXES_FILE = "hu_suffixes.tsv"
        const val END_COSTS_FILE = "end_costs.tsv"
        val MORPH_PACK_FILES = listOf(STEMS_FILE, SUFFIXES_FILE, END_COSTS_FILE)
        const val DEFAULT_EMIT_PRUNING_MARGIN = 6.0f
    }

    private class Cached(val fingerprint: String, val lexicon: CtcMorphLexicon)

    private val cache = HashMap<String, Cached>()

    fun packDir(language: String): File = File(File(filesDir, "langpacks"), language)

    fun hasMorphTables(language: String): Boolean {
        val dir = packDir(language)
        return File(dir, STEMS_FILE).isFile && File(dir, SUFFIXES_FILE).isFile
    }

    private fun fingerprint(dir: File): String {
        val s = File(dir, STEMS_FILE)
        val x = File(dir, SUFFIXES_FILE)
        val e = File(dir, END_COSTS_FILE)
        return "${s.length()}:${s.lastModified()}|${x.length()}:${x.lastModified()}|${e.length()}:${e.lastModified()}"
    }

    /**
     * Return a cached [CtcMorphLexicon] for [language], or `null` if the installed pack does
     * not ship morphological tables. Reloads automatically if the pack files change on disk.
     */
    fun lexiconFor(language: String): CtcMorphLexicon? {
        if (!hasMorphTables(language)) {
            cache.remove(language)
            return null
        }
        val dir = packDir(language)
        val fp = fingerprint(dir)
        cache[language]?.let { if (it.fingerprint == fp) return it.lexicon }
        val morph = CtcMorphology.load(dir)
        val lex = CtcMorphLexicon(morph)
        cache[language] = Cached(fp, lex)
        return lex
    }

    /**
     * Decode [emissions] against the morphological lexicon for [language], returning the raw
     * [CtcCandidate] list and a per-swipe map of `a-z key path -> accented surface forms`.
     */
    fun decodeWithSurfaceForms(
        language: String,
        emissions: CtcEmissions,
        params: CtcScoringParams,
        prior: CtcLearnedPrior = CtcLearnedPrior.NONE,
        priority: CtcPriorityBonus = CtcPriorityBonus.NONE,
        emitPruningMargin: Float = DEFAULT_EMIT_PRUNING_MARGIN,
    ): Pair<List<CtcCandidate>, Map<String, List<CtcMorphSurfaceForm>>>? {
        val lex = lexiconFor(language) ?: return null
        val root = lex.root()
        val cands = CtcBeamDecoder.decode(
            emissions = emissions,
            root = root,
            alphabetSize = CtcMorphology.ALPHABET.length,
            params = params,
            prior = prior,
            priority = priority,
            emitPruningMargin = emitPruningMargin,
        )
        val forms = LinkedHashMap<String, List<CtcMorphSurfaceForm>>(cands.size)
        for (c in cands) {
            var node: CtcLexiconNode? = root
            for (ch in c.word) {
                val targetIdx = CtcMorphology.ALPHABET.indexOf(ch)
                var next: CtcLexiconNode? = null
                val cur = node ?: break
                for (i in 0 until cur.childCount) {
                    if (cur.childCharIdx(i) == targetIdx) {
                        next = cur.childAt(i)
                        break
                    }
                }
                node = next
            }
            val sf = node?.surfaceForms
            if (!sf.isNullOrEmpty()) forms[c.word] = sf
        }
        return cands to forms
    }
}
