package com.doxigo.tv30

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class PersonFactsTest {
    /** getString over the shipped strings_person.xml of [dir] ("values" is Persian), so the real wording is what's checked. */
    private fun words(dir: String): (Int) -> String {
        val xml = File("src/main/res/$dir/strings_person.xml").readText()
        return { id ->
            val name = R.string::class.java.fields.first { it.getInt(null) == id }.name
            Regex("<string name=\"$name\">(.*?)</string>").find(xml)!!.groupValues[1]
        }
    }

    private fun fa(birthday: String?, deathday: String? = null, place: String? = null) =
        lifeFacts(birthday, deathday, place, "fa", words("values"), today = "2026-12-08")

    private fun en(birthday: String?, deathday: String? = null, place: String? = null) =
        lifeFacts(birthday, deathday, place, "en", words("values-en"), today = "2026-12-08")

    @Test
    fun livingWithPlace() {
        // The place between marks of the line's direction, so Persian digits near it keep their side of it.
        assertEquals(listOf("۶۴ ساله", "زادهٔ ۳ ژوئیهٔ ۱۹۶۲ در \u200FSyracuse, New York, USA\u200F"), fa("1962-07-03", place = "Syracuse, New York, USA"))
        assertEquals(listOf("Age 64", "Born 3 July 1962 in \u200ESyracuse, New York, USA\u200E"), en("1962-07-03", place = "Syracuse, New York, USA"))
    }

    @Test
    fun livingWithoutPlace() {
        assertEquals(listOf("۶۴ ساله", "زادهٔ ۳ ژوئیهٔ ۱۹۶۲"), fa("1962-07-03"))
        assertEquals(listOf("Age 64", "Born 3 July 1962"), en("1962-07-03", place = " "))
    }

    @Test
    fun ageTurnsOnTheBirthday() {
        assertEquals("Age 63", en("1962-12-09")[0]) // the day before
        assertEquals("Age 64", en("1962-12-08")[0]) // the day itself
    }

    @Test
    fun deceased() {
        // James Dean: died before his 25th birthday came round. No place: the line stays short.
        assertEquals(listOf("۱۹۳۱ – ۳۰ سپتامبر ۱۹۵۵", "درگذشته در ۲۴ سالگی"), fa("1931-02-08", "1955-09-30", "Marion, Indiana, USA"))
        assertEquals(listOf("1931 – 30 September 1955", "Died at 24"), en("1931-02-08", "1955-09-30"))
        assertEquals("Died at 23", en("1931-10-01", "1955-09-30")[1]) // a day short of 24
        assertEquals("Died at 24", en("1931-09-30", "1955-09-30")[1]) // on the birthday
    }

    @Test
    fun missingOrUnreadableDatesSayNothing() {
        assertEquals(emptyList<String>(), en(null, place = "Syracuse, New York, USA"))
        assertEquals(emptyList<String>(), fa(null, "1955-09-30"))
        assertEquals(emptyList<String>(), en("1962"))
        assertEquals(emptyList<String>(), en("1931-02-08", "sometime")) // not an age they never reached
        assertEquals(emptyList<String>(), en("2030-01-01")) // born after today
    }
}
