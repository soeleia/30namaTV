package com.doxigo.tv30

import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.CuesWithTiming
import org.junit.Assert.assertEquals
import org.junit.Test

class DualSubtitlesTest {
    private val fa = "\u2067سلام\u2069"
    private val en = "\u2066Hello.\u2069"

    private fun stack(upper: String, upperLanguage: String?, lower: String, lowerLanguage: String?) =
        stackSubtitles(upper, upperLanguage, lower, lowerLanguage, 0f).toString()

    @Test fun theMainSubtitleSitsOnTopWhateverItsLanguage() {
        assertEquals("$fa\n$en", stack("سلام", "fa", "Hello.", "en"))
        assertEquals("$en\n$fa", stack("Hello.", "en", "سلام", "fa"))
        assertEquals("$en\n\u2066Hola.\u2069", stack("Hello.", "en", "Hola.", "es"))
    }

    @Test fun oneSubtitleAloneLeavesNoEmptyLine() {
        assertEquals(fa, stack("سلام", "fa", "", "en"))
        assertEquals(en, stack("", null, "Hello.", "en"))
        assertEquals("", stack("", "fa", "", "en"))
        assertEquals(en, stackSubtitles("", "fa", "Hello.", "en", 0.45f).toString()) // nor a gap
    }

    @Test fun eachLineKeepsItsOwnDirection() {
        assertEquals("\u2066One.\u2069\n\u2066Two.\u2069", stack("One.\nTwo.", "en", "", "fa"))
        assertEquals("\u2067مرحبا\u2069", stack("مرحبا", "ar", "", "en"))
    }

    private fun cues(vararg ms: Pair<Long, Long>) =
        ms.map { (from, to) -> CuesWithTiming(listOf(Cue.Builder().setText("$from").build()), from * 1000, (to - from) * 1000) }

    /** Where [lower]'s cues start and end once paired with [upper]'s, in ms. */
    private fun edges(lower: List<CuesWithTiming>, upper: List<CuesWithTiming>, shiftMs: Long = 0) =
        paired(lower, upper, shiftMs * 1000).map { it.startTimeUs / 1000 to it.endTimeUs / 1000 }

    @Test fun aLowerLineLastsAsLongAsTheUpperOneItTranslates() {
        // Late in and early out: it takes the upper line's edges. Early in and late out: it keeps its own.
        assertEquals(listOf(1_000L to 3_000L), edges(cues(1_300L to 2_600L), cues(1_000L to 3_000L)))
        assertEquals(listOf(700L to 3_400L), edges(cues(700L to 3_400L), cues(1_000L to 3_000L)))
        // Two under one: the first holds until the second, the second until the upper line's end.
        assertEquals(listOf(1_000L to 2_500L, 2_500L to 5_000L), edges(cues(1_200L to 2_200L, 2_500L to 4_500L), cues(1_000L to 5_000L)))
    }

    @Test fun aLineOnlyBrushingAnUpperOneIsLeftAlone() {
        assertEquals(listOf(1_000L to 3_100L), edges(cues(1_000L to 3_100L), cues(3_000L to 6_000L)))
        assertEquals(listOf(8_000L to 9_000L), edges(cues(8_000L to 9_000L), cues(3_000L to 6_000L)))
    }

    @Test fun pairingNeverRunsIntoANeighbour() {
        assertEquals(listOf(1_000L to 2_000L, 2_000L to 4_000L), edges(cues(1_000L to 2_000L, 2_100L to 4_000L), cues(1_000L to 2_000L, 1_900L to 4_000L)))
    }

    @Test fun pairingFollowsEachSubtitlesOffset() {
        // The lower file runs 10 s behind: its 1.3 s shows at the upper one's 11.3 s.
        assertEquals(listOf(1_000L to 3_000L), edges(cues(1_300L to 2_600L), cues(11_000L to 13_000L), shiftMs = 10_000))
        assertEquals(listOf(1_300L to 2_600L), edges(cues(1_300L to 2_600L), cues(11_000L to 13_000L)))
    }
}
