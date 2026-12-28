package tribixbite.cleverkeys.swipe.ctc

/**
 * Surface form + app-scale log-frequency for a morphological lexicon node.
 *
 * Multiple Hungarian words can share one a–z key path (e.g. `hazaimban` -> `házaimban`,
 * `hazaimban`). [CtcMorphLexicon] attaches all valid accented surface forms to the node.
 */
data class CtcMorphSurfaceForm(
    val word: String,
    val logFreq: Double,
)

/**
 * Minimal node contract walked by [CtcBeamDecoder].
 *
 * Implemented by both the static [CtcLexiconTrie.Node] and the lazily composed
 * [CtcMorphLexicon] node, so one CTC beam decoder serves fixed wordlists and
 * agglutinative stem+suffix grammars without duplicating search logic.
 */
interface CtcLexiconNode {
    /** Dense unique id within a decode call (used as the beam merge key). */
    val id: Int

    /** 0-based emission column index in the active alphabet (`-1` for the root). */
    val charIdx: Int

    /** Character depth from the root (`0` for the root). */
    val depth: Int

    /** True when this node completes a valid word. */
    val isWord: Boolean

    /** App-scale log-frequency (`ln(freq)` where `freq in 1..255`). */
    val logFreq: Double

    /** Number of outgoing character transitions from this node. */
    val childCount: Int

    /** Emission column index of the [index]-th child without forcing lazy child allocation. */
    fun childCharIdx(index: Int): Int = childAt(index).charIdx

    /** Outgoing child at [index] in `0 until childCount`. */
    fun childAt(index: Int): CtcLexiconNode

    /** Projected a–z (or active-alphabet) key path from the root to this node. */
    fun word(): String

    /**
     * Optional accented surface forms for this node, ordered best-first.
     * Static tries leave this empty (they map accents via `CtcSurfaceForms`).
     */
    val surfaceForms: List<CtcMorphSurfaceForm>
        get() = emptyList()
}
