package com.spaceview.app.common

import com.spaceview.engine.Quality
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.roundToInt

/**
 * RC2 shell audit MAJOR 1: the badge hints sit next to the ± on every result card, so they must never promise a
 * fixed absolute margin the ± contradicts ("within half a centimetre" next to a GOOD 3 m wall at ± 3 cm). GOOD is
 * relative (≤ 1 %, or ≤ 5 mm on small items: engine Quality); its hint must say exactly that.
 */
class AccuracyHintCopyTest {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    /** A length with a unit, or a unit word: "5 mm", "2cm", "half a centimetre", Hindi "सेंटीमीटर". */
    private val absoluteAmount = Regex("""\d+([.,]\d+)?\s*(mm|cm|m)\b|centimet|millimet|सेंटीमीटर|मिलीमीटर""", RegexOption.IGNORE_CASE)

    private fun hints(locale: String): Map<String, String> {
        val file = File(res, "$locale/strings.xml")
        assertTrue(file.path, file.isFile)
        val text = file.readText()
        return listOf("good", "fair", "rough").associateWith { q ->
            val m = Regex("""<string name="accuracy_${q}_hint"[^>]*>(.*?)</string>""").find(text)
            assertNotNull("accuracy_${q}_hint in $locale", m)
            m!!.groupValues[1]
        }
    }

    @Test
    fun `no hint states an absolute margin on its own`() {
        for (locale in listOf("values", "values-hi")) {
            for ((q, hint) in hints(locale)) {
                if (absoluteAmount.containsMatchIn(hint)) {
                    assertTrue("$locale accuracy_${q}_hint states an absolute margin without the relative one: $hint", hint.contains("%"))
                }
            }
        }
    }

    @Test
    fun `the Good hint matches the engine's thresholds and points at the ±`() {
        val percent = "${(Quality.GOOD_REL * 100).roundToInt()}%"
        val smallItems = "${(Quality.GOOD_ABS * 1000).roundToInt()} mm"
        for (locale in listOf("values", "values-hi")) {
            val good = hints(locale).getValue("good")
            assertTrue("$locale: $good", good.contains(percent))
            assertTrue("$locale: $good", good.contains(smallItems))
            assertTrue("$locale: $good", good.contains("±"))
        }
    }

    @Test
    fun `Fair and Rough hints name no amount at all`() {
        for (locale in listOf("values", "values-hi")) {
            val h = hints(locale)
            for (q in listOf("fair", "rough")) {
                assertFalse("$locale accuracy_${q}_hint: ${h.getValue(q)}", absoluteAmount.containsMatchIn(h.getValue(q)))
                assertFalse("$locale accuracy_${q}_hint: ${h.getValue(q)}", h.getValue(q).contains("%"))
            }
        }
    }
}
