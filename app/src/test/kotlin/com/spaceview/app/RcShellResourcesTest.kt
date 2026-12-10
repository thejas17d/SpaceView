package com.spaceview.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** RC2 shell audit items 8, 11, 12, 14: resources and build inputs that only a device would otherwise catch. */
class RcShellResourcesTest {
    private val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun strings(file: File): Map<String, String> =
        Regex("""<string name="([a-z0-9_]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(file.readText()).associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun `every new string has a Hindi twin with the same placeholders`() {
        val en = strings(File(main, "res/values/strings_rc2_shell.xml"))
        val hi = strings(File(main, "res/values-hi/strings_rc2_shell.xml"))
        assertEquals(en.keys, hi.keys)
        val placeholder = Regex("""%\d\$[sd]""")
        for ((key, text) in en) {
            assertEquals(key, placeholder.findAll(text).map { it.value }.toSet(), placeholder.findAll(hi.getValue(key)).map { it.value }.toSet())
            assertTrue("$key: unescaped apostrophe", !Regex("""(?<!\\)'""").containsMatchIn(text))
        }
    }

    @Test
    fun `Help privacy names the advertising ID and approximate location, like the policy`() {
        val en = strings(File(main, "res/values/strings_rc2_shell.xml")).getValue("help_privacy_body_rc2")
        assertTrue(en.contains("advertising ID"))
        assertTrue(en.contains("approximate location"))
        val hi = strings(File(main, "res/values-hi/strings_rc2_shell.xml")).getValue("help_privacy_body_rc2")
        assertTrue(hi.contains("Advertising ID"))
        assertTrue(hi.contains("लोकेशन"))
    }

    @Test
    fun `per-app language lists exactly the shipped locales`() {
        val config = File(main, "res/xml/locales_config.xml").readText()
        val locales = Regex("""<locale android:name="([^"]+)"""").findAll(config).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("en", "hi"), locales)
        assertTrue(File(main, "AndroidManifest.xml").readText().contains("""android:localeConfig="@xml/locales_config""""))
        // main is <app>/src/main.
        val gradle = File(main.absoluteFile.parentFile.parentFile, "build.gradle.kts").readText()
        assertTrue(gradle.contains("""localeFilters += listOf("en", "hi")"""))
    }

    @Test
    fun `the startup baseline profile covers the activity, navigation and Home`() {
        val profile = File(main, "baseline-prof.txt").readText()
        for (rule in listOf(
            "HSPLcom/spaceview/app/MainActivity**->**(**)**",
            "HSPLcom/spaceview/app/nav/**->**(**)**",
            "HSPLcom/spaceview/app/ui/home/**->**(**)**",
            "HSPLcom/spaceview/app/ui/theme/**->**(**)**",
        )) {
            assertTrue(rule, profile.lines().any { it.trim() == rule })
        }
    }
}
