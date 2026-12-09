package dev.kolektyv.phpstorm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.Properties

class I18nTest {
    @After
    fun reset() {
        I18n.override = null
    }

    private fun load(code: String?): Properties {
        val name = "/messages/KolektyvBundle" + (code?.let { "_$it" } ?: "") + ".properties"
        val stream = I18nTest::class.java.getResourceAsStream(name)
        assertNotNull("no bundle $name", stream)
        return Properties().apply { stream!!.reader(Charsets.UTF_8).use { load(it) } }
    }

    private fun placeholders(s: String) = Regex("\\{\\d+}").findAll(s).map { it.value }.toSortedSet()

    @Test
    fun everyLanguageOfTheHubHasAFullBundleWithTheSamePlaceholders() {
        val base = load(null)
        assertEquals(32, I18n.LANGUAGES.size)
        for ((code, _) in I18n.LANGUAGES.filter { it.first != "en" }) {
            val p = load(code)
            assertEquals("keys of $code", base.stringPropertyNames(), p.stringPropertyNames())
            for (key in base.stringPropertyNames()) {
                val value = p.getProperty(key)
                assertTrue("$code $key is empty", value.isNotBlank())
                assertEquals("placeholders of $code $key", placeholders(base.getProperty(key)), placeholders(value))
            }
        }
    }

    @Test
    fun chosenLanguageIsUsedAndEnglishIsTheFallback() {
        I18n.override = "en"
        assertEquals("Approve plan", I18n.message("decision.approve"))
        I18n.override = "uk"
        assertEquals("Затвердити план", I18n.message("decision.approve"))
        assertEquals("Помилка: з'єднання", I18n.message("error.prefix", "з'єднання"))
        assertEquals("1. Вузол — running, спроб: 2", I18n.message("card.node", 1, "Вузол", "running", 2))
    }

    @Test
    fun systemLanguageMapsToASupportedCode() {
        assertEquals("uk", I18n.systemLanguage(Locale.forLanguageTag("uk-UA")))
        assertEquals("nb", I18n.systemLanguage(Locale.forLanguageTag("no-NO")))
        assertEquals("nb", I18n.systemLanguage(Locale.forLanguageTag("nn")))
        assertEquals("de", I18n.systemLanguage(Locale.GERMANY))
        assertEquals("en", I18n.systemLanguage(Locale.JAPAN))
    }

    @Test
    fun placeholdersAreLiteralAndApostrophesStay() {
        assertEquals("l'IDE 5", I18n.format("l'IDE {0}", arrayOf(5)))
        assertEquals("{1}", I18n.format("{1}", arrayOf("x")))
        // a value with a literal placeholder is not substituted again (review: «{1} / B», not «B / B»)
        assertEquals("{1} / B", I18n.format("{0} / {1}", arrayOf("{1}", "B")))
        assertEquals("a \$1 b", I18n.format("{0}", arrayOf("a \$1 b")))
    }
}
