package tribixbite.cleverkeys.swipe.ctc

import java.io.File
import java.nio.file.Files
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CtcMorphLexiconTest {

    private fun syntheticEmissions(path: String): CtcEmissions {
        val alpha = CtcMorphology.ALPHABET
        val numClasses = alpha.length + 1 // +1 for blank
        val blank = alpha.length
        val frames = path.length * 2
        val data = FloatArray(frames * numClasses) { -10.0f }
        for (i in path.indices) {
            val c = alpha.indexOf(path[i])
            data[(i * 2) * numClasses + c] = -0.05f
            data[(i * 2 + 1) * numClasses + blank] = -0.05f
        }
        return CtcEmissions(data, frames, numClasses)
    }

    @Test
    fun decodesComposedHungarianFormAndExplicitlyRejectsHarmonyViolation() {
        val stems = listOf(
            "ház\tNC\tB\t-\t1000.0\tház",
        )
        val suffixes = listOf(
            "NC\tB\t-\tai\tPP\tB\t1.5\tPL.POSS",
            "PP\tB\t-\tm\tPI\tB\t1.0\t1SG",
            "PI\tB\t-\tban\tEND\tB\t0.8\tINE",
            "PI\tF\t-\tben\tEND\tF\t0.8\tINE",
            "NC\tF\t-\tben\tEND\tF\t0.8\tINE",
        )
        val morph = CtcMorphology.fromLines(stems, suffixes)
        val lexicon = CtcMorphLexicon(morph)
        val params = CtcScoringParams.tunedV2(beamWidth = 100, topK = 5)

        val valid = CtcBeamDecoder.decode(
            emissions = syntheticEmissions("hazaimban"),
            root = lexicon.root(),
            alphabetSize = CtcMorphology.ALPHABET.length,
            params = params,
        )
        assertTrue("Expected non-empty candidates", valid.isNotEmpty())
        assertEquals("hazaimban", valid.first().word)

        // Back stem `ház` + front suffix `ben` must not be accepted.
        val invalid = CtcBeamDecoder.decode(
            emissions = syntheticEmissions("hazben"),
            root = lexicon.root(),
            alphabetSize = CtcMorphology.ALPHABET.length,
            params = params,
        )
        assertFalse("Harmony violation hazben must be rejected", invalid.any { it.word == "hazben" })
    }

    @Test
    fun acceptsVerbFinalStatesVcAndVp() {
        val stems = listOf(
            "vár\tVC\tB\t-\t1000.0\tvár",
            "várt\tVP\tB\t-\t500.0\tvár",
        )
        val suffixes = listOf(
            "VC\tB\t-\tok\tEND\tB\t1.0\t1SG",
        )
        val morph = CtcMorphology.fromLines(stems, suffixes)
        val lexicon = CtcMorphLexicon(morph)
        val params = CtcScoringParams.tunedV2(beamWidth = 100, topK = 5)

        val vc = CtcBeamDecoder.decode(
            emissions = syntheticEmissions("var"),
            root = lexicon.root(),
            alphabetSize = CtcMorphology.ALPHABET.length,
            params = params,
        )
        assertEquals("var", vc.firstOrNull()?.word)

        val vp = CtcBeamDecoder.decode(
            emissions = syntheticEmissions("vart"),
            root = lexicon.root(),
            alphabetSize = CtcMorphology.ALPHABET.length,
            params = params,
        )
        assertEquals("vart", vp.firstOrNull()?.word)
    }

    @Test
    fun endCostsFileLoadsAndUpdatesScoreOnChange() {
        val filesDir = Files.createTempDirectory("ck_morph_pack_test").toFile()
        try {
            val packDir = File(File(filesDir, "langpacks"), "hu").apply { mkdirs() }
            File(packDir, CtcMorphPackLoader.STEMS_FILE).writeText("ház\tNC\tB\t-\t1000.0\tház\n")
            File(packDir, CtcMorphPackLoader.SUFFIXES_FILE).writeText("NC\tB\t-\tban\tEND\tB\t0.5\tINE\n")
            val endFile = File(packDir, CtcMorphPackLoader.END_COSTS_FILE)
            endFile.writeText("state\tcost\nNC\t0.1\nEND\t0.0\n")

            val loader = CtcMorphPackLoader(filesDir)
            val params = CtcScoringParams.tunedV2(beamWidth = 100, topK = 5)
            val lowCostRes = loader.decodeWithSurfaceForms("hu", syntheticEmissions("haz"), params)
            assertNotNull(lowCostRes)
            val lowScore = lowCostRes!!.first.first { it.word == "haz" }.finalScore

            // Increase NC termination cost substantially; fingerprint must reload and lower score.
            endFile.writeText("state\tcost\nNC\t8.0\nEND\t0.0\n")
            endFile.setLastModified(endFile.lastModified() + 2000L)
            val highCostRes = loader.decodeWithSurfaceForms("hu", syntheticEmissions("haz"), params)
            assertNotNull(highCostRes)
            val highScore = highCostRes!!.first.first { it.word == "haz" }.finalScore

            assertTrue(
                "Higher NC end_cost must reduce haz score (low=$lowScore, high=$highScore)",
                highScore < lowScore,
            )
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun lazyMorphLexiconMatchesExplicitlyExpandedReferenceTrie() {
        val stems = listOf(
            "ház\tNC\tB\t-\t1000.0\tház",
            "házak\tPLU\tB\t-\t200.0\tház",
            "kar\tNC\tB\t-\t800.0\tkar",
            "kár\tNC\tB\t-\t300.0\tkár",
        )
        val suffixes = listOf(
            "NC\tB\t-\tban\tEND\tB\t1.0\tINE",
            "PLU\tB\t-\tban\tEND\tB\t1.0\tINE",
        )
        val endCosts = listOf(
            "state\tcost",
            "NC\t0.8",
            "PLU\t0.5",
            "END\t0.0",
        )
        val morph = CtcMorphology.fromLines(stems, suffixes, endCosts, suffixScale = 0.5)
        val lazyLex = CtcMorphLexicon(morph)

        // Build explicit reference CtcLexiconTrie with exact same expanded forms and 1..255 byte freqs.
        // CtcLexiconTrie.insert(word, freq) computes ln(freq + 1e-10) internally.
        val maxFreq = 1000.0
        val expanded = mapOf(
            "haz" to CtcMorphology.appByteFreq(ln(1000.0) - 0.8 * 0.5, maxFreq).toDouble(),
            "hazban" to CtcMorphology.appByteFreq(ln(1000.0) - 1.0 * 0.5, maxFreq).toDouble(),
            "hazak" to CtcMorphology.appByteFreq(ln(200.0) - 0.5 * 0.5, maxFreq).toDouble(),
            "hazakban" to CtcMorphology.appByteFreq(ln(200.0) - 1.0 * 0.5, maxFreq).toDouble(),
            // Homographs "kar" (800) and "kár" (300) share key path "kar"; best freq is "kar".
            "kar" to CtcMorphology.appByteFreq(ln(800.0) - 0.8 * 0.5, maxFreq).toDouble(),
            "karban" to CtcMorphology.appByteFreq(ln(800.0) - 1.0 * 0.5, maxFreq).toDouble(),
        )
        val refTrie = CtcLexiconTrie(CtcMorphology.ALPHABET.toCharArray())
        for ((w, freq) in expanded) {
            refTrie.insert(w, freq)
        }

        val params = CtcScoringParams.tunedV2(beamWidth = 100, topK = 5)
        for (probe in listOf("haz", "hazban", "hazakban", "kar", "karban")) {
            val em = syntheticEmissions(probe)
            val lazyOut = CtcBeamDecoder.decode(em, lazyLex.root(), CtcMorphology.ALPHABET.length, params)
            val refOut = CtcBeamDecoder.decode(em, refTrie, params)
            assertEquals("Word order mismatch for $probe", refOut.map { it.word }, lazyOut.map { it.word })
            for (i in refOut.indices) {
                assertEquals(
                    "Score mismatch for $probe[${refOut[i].word}]",
                    refOut[i].finalScore,
                    lazyOut[i].finalScore,
                    1e-4,
                )
            }
        }

        // Verify accented surface form ordering for homograph key path "kar" -> ["kar", "kár"].
        val root = lazyLex.root()
        var node: CtcLexiconNode? = root
        for (ch in "kar") {
            val idx = CtcMorphology.ALPHABET.indexOf(ch)
            val cur = node!!
            node = (0 until cur.childCount).firstOrNull { cur.childCharIdx(it) == idx }?.let { cur.childAt(it) }
        }
        assertEquals(listOf("kar", "kár"), node!!.surfaceForms.map { it.word })
    }
}
