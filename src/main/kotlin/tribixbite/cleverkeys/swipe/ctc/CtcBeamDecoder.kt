package tribixbite.cleverkeys.swipe.ctc

/**
 * A decoded candidate word with its score components.
 */
data class CtcCandidate(
    val word: String,
    val finalScore: Double,
    val ctcScore: Double,
    val length: Int,
    val logFreq: Double,
    val learnedBonus: Double = 0.0,
    val priorityBonus: Double = 0.0,
)

/**
 * FUTO-style single-stream CTC trie-beam decoder.
 */
object CtcBeamDecoder {

    /** One beam hypothesis; only [score] mutates during the per-frame MAX-merge. */
    private class Hyp(var score: Double, val node: CtcLexiconNode, val blankEnded: Boolean)

    fun greedy(emissions: CtcEmissions, alphabet: CharArray): String {
        val sb = StringBuilder()
        var prev = -1
        val nLetters = alphabet.size
        val blank = emissions.blankIndex
        for (t in 0 until emissions.frames) {
            var best = 0
            var bestVal = emissions.at(t, 0)
            for (c in 1 until emissions.numClasses) {
                val v = emissions.at(t, c)
                if (v > bestVal) { bestVal = v; best = c }
            }
            if (best != prev && best != blank && best < nLetters) sb.append(alphabet[best])
            prev = best
        }
        return sb.toString()
    }

    /**
     * Decode [emissions] against a static [CtcLexiconTrie].
     */
    fun decode(
        emissions: CtcEmissions,
        trie: CtcLexiconTrie,
        params: CtcScoringParams,
        prior: CtcLearnedPrior = CtcLearnedPrior.NONE,
        priority: CtcPriorityBonus = CtcPriorityBonus.NONE,
    ): List<CtcCandidate> = decode(
        emissions = emissions,
        root = trie.root,
        alphabetSize = trie.alphabet.size,
        params = params,
        prior = prior,
        priority = priority,
    )

    /**
     * Decode [emissions] against any [CtcLexiconNode] root (static trie or lazily composed
     * morphological lexicon).
     *
     * @param emitPruningMargin when finite, skips outgoing child transitions whose frame
     *   log-emission is more than this margin below the frame's best letter emission, avoiding
     *   lazy node allocation on impossible letters in [CtcMorphLexicon].
     */
    fun decode(
        emissions: CtcEmissions,
        root: CtcLexiconNode,
        alphabetSize: Int,
        params: CtcScoringParams,
        prior: CtcLearnedPrior = CtcLearnedPrior.NONE,
        priority: CtcPriorityBonus = CtcPriorityBonus.NONE,
        emitPruningMargin: Float = Float.POSITIVE_INFINITY,
    ): List<CtcCandidate> {
        require(emissions.alphabetSize == alphabetSize) {
            "emissions alphabet size ${emissions.alphabetSize} != trie alphabet size $alphabetSize"
        }
        val frames = emissions.frames
        val blank = emissions.blankIndex
        val beamWidth = params.beamWidth
        val lpOnly = params.gammaPrune == 0.0 && params.betaPrune == 0.0
        val pruneEmit = emitPruningMargin.isFinite()

        var beam = ArrayList<Hyp>(2)
        beam.add(Hyp(0.0, root, false))

        for (t in 0 until frames) {
            val blankLp = emissions.at(t, blank).toDouble()
            val emitFloor = if (pruneEmit) {
                var bestLetter = Float.NEGATIVE_INFINITY
                for (c in 0 until alphabetSize) {
                    val v = emissions.at(t, c)
                    if (v > bestLetter) bestLetter = v
                }
                bestLetter - emitPruningMargin
            } else {
                Float.NEGATIVE_INFINITY
            }
            val nxt = LinkedHashMap<Long, Hyp>()

            for (h in beam) {
                val node = h.node
                val score = h.score

                // A: emit blank -> stay on node, blankEnded = true.
                run {
                    val key = (node.id.toLong() shl 1) or 1L
                    val s = score + blankLp
                    val cur = nxt[key]
                    if (cur == null) nxt[key] = Hyp(s, node, true)
                    else if (cur.score < s) cur.score = s
                }

                // B: emit character -> advance to each child, blankEnded = false.
                val nChildren = node.childCount
                for (childIndex in 0 until nChildren) {
                    val c = node.childCharIdx(childIndex)
                    val emit = emissions.at(t, c)
                    if (pruneEmit && emit < emitFloor) continue
                    val child = node.childAt(childIndex)
                    val s = score + emit.toDouble()
                    val key = child.id.toLong() shl 1
                    val cur = nxt[key]
                    if (cur == null) nxt[key] = Hyp(s, child, false)
                    else if (cur.score < s) cur.score = s
                }

                // C: repeat the node's own character -> stay, blankEnded = false.
                if (!h.blankEnded && node.depth > 0) {
                    val s = score + emissions.at(t, node.charIdx).toDouble()
                    val key = node.id.toLong() shl 1
                    val cur = nxt[key]
                    if (cur == null) nxt[key] = Hyp(s, node, false)
                    else if (cur.score < s) cur.score = s
                }
            }

            var cand = ArrayList(nxt.values)
            if (cand.size > beamWidth) {
                cand = ArrayList(cand.sortedByDescending { pruneScore(it.score, it.node.depth, params, lpOnly) })
                cand.subList(beamWidth, cand.size).clear()
            }
            beam = cand
            if (beam.isEmpty()) break
        }

        val best = LinkedHashMap<String, CtcCandidate>()
        for (h in beam) {
            val node = h.node
            if (!node.isWord || node.depth == 0) continue
            val len = node.depth
            val l = if (len > 1) len else 1
            val ctc = h.score
            val baseScore = ctc / Math.pow(l.toDouble(), params.gamma) +
                params.beta * len + params.lambda * node.logFreq
            val word = node.word()
            val bonus = if (prior === CtcLearnedPrior.NONE) 0.0
                else prior.bonusFor(word, node.logFreq, params.lambda)
            val userBonus = if (priority.isEmpty) 0.0 else priority.bonusFor(word)
            val finalScore = baseScore + bonus + userBonus
            val prev = best[word]
            if (prev == null || prev.finalScore < finalScore) {
                best[word] = CtcCandidate(word, finalScore, ctc, len, node.logFreq, bonus, userBonus)
            }
        }
        return best.values.sortedByDescending { it.finalScore }.take(params.topK)
    }

    private fun pruneScore(score: Double, depth: Int, params: CtcScoringParams, lpOnly: Boolean): Double {
        if (lpOnly) return score
        val d = if (depth > 0) depth else 1
        return score / Math.pow(d.toDouble(), params.gammaPrune) + params.betaPrune * depth
    }
}
