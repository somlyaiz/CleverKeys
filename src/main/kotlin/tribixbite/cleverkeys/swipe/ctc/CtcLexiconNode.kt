package tribixbite.cleverkeys.swipe.ctc

/** An accented surface form on a key path, with its AOSP-scale log-frequency. */
data class CtcMorphSurfaceForm(val word: String, val logFreq: Double)

/**
 * Minimal node contract traversed by [CtcBeamDecoder].
 *
 * Both static tries ([CtcTrieNode]) and lazily composed morphological lexicons
 * ([CtcMorphLexicon]) implement this interface so the CTC beam algorithm stays shared.
 */
interface CtcLexiconNode {
    /** Stable unique node identity within one root (used as the beam dedup key). */
    val id: Int
    /** Emission-column index of the incoming key, or `-1` for the root. */
    val charIdx: Int
    /** Number of characters from the root to this node (== word length). */
    val depth: Int
    /** True when the path from root to this node spells a complete word. */
    val isWord: Boolean
    /** AOSP-scale log-frequency, or `0.0` for non-word nodes. */
    val logFreq: Double
    /** Number of child edges. */
    val childCount: Int
    /** The [index]-th child in deterministic order. */
    fun childAt(index: Int): CtcLexiconNode
    /** The a–z key path spelled by root→this. */
    fun word(): String
    /** Optional accented surface forms for this key path, most frequent first. */
    val surfaceForms: List<CtcMorphSurfaceForm> get() = emptyList()
}
