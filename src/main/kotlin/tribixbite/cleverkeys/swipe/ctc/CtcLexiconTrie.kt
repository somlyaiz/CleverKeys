package tribixbite.cleverkeys.swipe.ctc

import kotlin.math.ln

/**
 * A single node in the [CtcLexiconTrie].
 */
class CtcTrieNode internal constructor(
    override val id: Int,
    override val charIdx: Int,
    val incomingChar: Char,
    override val depth: Int,
    internal val parent: CtcTrieNode?,
) : CtcLexiconNode {
    private var childSlot: Any? = null

    override var childCount: Int = 0
        private set

    internal fun childFor(ch: Char): CtcTrieNode? {
        val slot = childSlot ?: return null
        if (slot is CtcTrieNode) return if (slot.incomingChar == ch) slot else null
        @Suppress("UNCHECKED_CAST")
        val nodes = slot as Array<CtcTrieNode?>
        for (i in 0 until childCount) {
            val child = nodes[i]!!
            if (child.incomingChar == ch) return child
        }
        return null
    }

    internal fun addChild(ch: Char, node: CtcTrieNode) {
        require(node.incomingChar == ch) { "edge '$ch' does not match the child's '${node.incomingChar}'" }
        when (val slot = childSlot) {
            null -> childSlot = node
            is CtcTrieNode -> {
                val nodes = arrayOfNulls<CtcTrieNode>(INITIAL_CHILD_CAPACITY)
                nodes[0] = slot
                nodes[1] = node
                childSlot = nodes
            }
            else -> {
                @Suppress("UNCHECKED_CAST")
                var nodes = slot as Array<CtcTrieNode?>
                if (childCount == nodes.size) {
                    nodes = nodes.copyOf(childCount * 2)
                    childSlot = nodes
                }
                nodes[childCount] = node
            }
        }
        childCount++
    }

    override fun childAt(index: Int): CtcTrieNode {
        if (index < 0 || index >= childCount) {
            throw IndexOutOfBoundsException("child $index of $childCount")
        }
        val slot = childSlot
        if (slot is CtcTrieNode) return slot
        @Suppress("UNCHECKED_CAST")
        return (slot as Array<CtcTrieNode?>)[index]!!
    }

    private companion object {
        const val INITIAL_CHILD_CAPACITY = 2
    }

    override fun word(): String {
        if (depth == 0) return ""
        val chars = CharArray(depth)
        var n: CtcTrieNode? = this
        var i = depth - 1
        while (n != null && n.depth > 0) {
            chars[i--] = n.incomingChar
            n = n.parent
        }
        return String(chars)
    }

    override var isWord: Boolean = false
        internal set

    override var logFreq: Double = 0.0
        internal set

    val children: List<CtcTrieNode>
        get() = List(childCount) { childAt(it) }
}

/**
 * Prefix trie over a fixed alphabet with per-word AOSP-scale log-frequencies.
 */
class CtcLexiconTrie(val alphabet: CharArray) {

    init {
        require(alphabet.isNotEmpty()) { "alphabet must not be empty" }
        require(alphabet.size <= CtcFeaturizer.MAX_KEYS) {
            "alphabet has ${alphabet.size} characters, but the emission head has " +
                "${CtcFeaturizer.MAX_KEYS} non-blank columns — a wider alphabet needs a " +
                "re-exported model"
        }
        require(alphabet.toSet().size == alphabet.size) {
            "alphabet has duplicate characters; emission columns must be one-to-one"
        }
    }

    private val charToIndex: Map<Char, Int> =
        HashMap<Char, Int>(alphabet.size * 2).apply {
            for (i in alphabet.indices) put(alphabet[i], i)
        }

    private var nextNodeId = 0

    val root: CtcTrieNode =
        CtcTrieNode(nextNodeId++, charIdx = -1, incomingChar = Char(0), depth = 0, parent = null)

    var wordCount: Int = 0
        private set

    val nodeCount: Int get() = nextNodeId

    fun charIndexOf(ch: Char): Int = charToIndex[ch] ?: -1

    fun insert(word: String, freq: Double) {
        require(word.isNotEmpty()) { "cannot insert an empty word" }
        var node = root
        for (ch in word) {
            val ci = charToIndex[ch]
                ?: throw IllegalArgumentException("char '$ch' in \"$word\" is not in the alphabet")
            val parent = node
            node = parent.childFor(ch) ?: CtcTrieNode(
                nextNodeId++, charIdx = ci, incomingChar = ch,
                depth = parent.depth + 1, parent = parent,
            ).also { parent.addChild(ch, it) }
        }
        if (!node.isWord) {
            wordCount++
            node.isWord = true
        }
        val lf = ln(freq + 1e-10)
        if (lf > node.logFreq || node.logFreq == 0.0) {
            node.logFreq = lf
        }
    }

    fun contains(word: String): Boolean {
        var node = root
        for (ch in word) {
            node = node.childFor(ch) ?: return false
        }
        return node.isWord
    }

    fun logFrequencyOf(word: String): Double? {
        var node = root
        for (ch in word) {
            node = node.childFor(ch) ?: return null
        }
        return if (node.isWord) node.logFreq else null
    }

    companion object {
        fun loadFromFrequencyMap(alphabet: CharArray, words: Map<String, Double>): CtcLexiconTrie {
            val trie = CtcLexiconTrie(alphabet)
            val alphabetSet = alphabet.toHashSet()
            for ((raw, freq) in words) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Trie load cancelled")
                val w = raw.lowercase()
                if (w.isEmpty() || w.any { it !in alphabetSet }) continue
                trie.insert(w, if (freq > 0.0) freq else 1.0)
            }
            return trie
        }

        fun loadStrippingNonAlphabet(alphabet: CharArray, words: Map<String, Double>): CtcLexiconTrie {
            val trie = CtcLexiconTrie(alphabet)
            val alphabetSet = alphabet.toHashSet()
            for ((raw, freq) in words) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Trie load cancelled")
                val stripped = buildString {
                    for (ch in raw.lowercase()) if (ch in alphabetSet) append(ch)
                }
                if (stripped.isEmpty()) continue
                trie.insert(stripped, if (freq > 0.0) freq else 1.0)
            }
            return trie
        }
    }
}
