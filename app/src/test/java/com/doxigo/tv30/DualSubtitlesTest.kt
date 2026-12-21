package com.doxigo.tv30

import org.junit.Assert.assertEquals
import org.junit.Test

class DualSubtitlesTest {
    private val fa = "\u2067سلام\u2069"
    private val en = "\u2066Hello.\u2069"

    @Test fun persianSitsOnTopWhicheverWasPickedFirst() {
        assertEquals("$fa\n$en", stackSubtitles("سلام", "fa", "Hello.", "en"))
        assertEquals("$fa\n$en", stackSubtitles("Hello.", "en", "سلام", "fa"))
    }

    @Test fun oneSubtitleAloneLeavesNoEmptyLine() {
        assertEquals(fa, stackSubtitles("سلام", "fa", "", "en"))
        assertEquals(en, stackSubtitles("", null, "Hello.", "en"))
        assertEquals("", stackSubtitles("", "fa", "", "en"))
    }

    @Test fun eachLineKeepsItsOwnDirection() {
        assertEquals("\u2066One.\u2069\n\u2066Two.\u2069", stackSubtitles("One.\nTwo.", "en", "", "fa"))
    }
}
