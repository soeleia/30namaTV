package com.doxigo.tv30

import org.junit.Assert.assertEquals
import org.junit.Test

/** Settings.pickQuality under the tallest picture the TV decodes (Decoders.maxHeight). */
class QualityCapTest {
    private val all = listOf("Auto", "1080p", "720p", "480p")

    @Test
    fun neverStartsAboveTheCap() {
        assertEquals(2, Settings.pickQuality(all, "1080p", cap = 720)) // the wish itself is too tall
        assertEquals(2, Settings.pickQuality(listOf("Auto", "1080p HQ", "720p"), "1080p", cap = 720))
        assertEquals(2, Settings.pickQuality(listOf("Auto", "2160p", "1080p", "720p"), "2160p", cap = 1080))
        assertEquals(3, Settings.pickQuality(all, "480p", cap = 720)) // a wish under the cap stands
    }

    @Test
    fun autoStaysAuto() {
        assertEquals(0, Settings.pickQuality(all, "Auto", cap = 480))
        assertEquals(0, Settings.pickQuality(listOf(null, "1080p"), "Auto", cap = 720))
    }

    @Test
    fun allAboveTheCapIsAsBefore() {
        val tall = listOf("Auto", "2160p", "1440p")
        assertEquals(Settings.pickQuality(tall, "2160p"), Settings.pickQuality(tall, "2160p", cap = 1080))
        assertEquals(Settings.pickQuality(tall, "1080p"), Settings.pickQuality(tall, "1080p", cap = 1080)) // the lowest, 1440p
        assertEquals(2, Settings.pickQuality(tall, "1080p", cap = 1080))
    }

    @Test
    fun underTheCapIsUnchanged() {
        for (wanted in listOf("Auto", "1080p", "720p", "480p", "360p")) {
            assertEquals(wanted, Settings.pickQuality(all, wanted), Settings.pickQuality(all, wanted, cap = 2160))
        }
        assertEquals(1, Settings.pickQuality(all, "1080p", cap = 1080)) // on the cap is under it
    }
}
