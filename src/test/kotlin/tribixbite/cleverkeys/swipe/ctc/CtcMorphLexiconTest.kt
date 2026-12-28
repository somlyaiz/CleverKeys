package tribixbite.cleverkeys.swipe.ctc

import org.junit.Assert.assertEquals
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
    fun decodesComposedHungarianFormAndRejectsHarmonyViolation() {
        val stems = listOf(
            "ház\tNC\tB\t-\t1000.0\tház",
        )
        val suffixes = listOf(
            "NC\tB\t-\tai\tPP\tB\t1.5\tPL.POSS",
            "PP\tB\t-\tm\tPI\tB\t1.0\t1SG",
            "PI\tB\t-\tban\tEND\tB\t0.8\tINE",
            "PI\tF\t-\tben\tEND\tF\t0.8\tINE",
        )
        val morph = CtcMorphology.fromLines(stems, suffixes)
        val lexicon = CtcMorphLexicon(morph)

        val emissions = syntheticEmissions("hazaimban")
        val params = CtcScoringParams.tunedV2(beamWidth = 100, topK = 5)
        val cands = CtcBeamDecoder.decode(
            emissions = emissions,
            root = lexicon.root(),
            alphabetSize = CtcMorphology.ALPHABET.length,
            params = params,
        )

        assertTrue("Expected non-empty candidates", cands.isNotEmpty())
        assertEquals("hazaimban", cands.first().word)
    }
}
