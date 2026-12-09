package dev.kolektyv.phpstorm

import com.intellij.openapi.application.ApplicationManager
import java.util.Locale
import java.util.MissingResourceException
import java.util.ResourceBundle
import java.util.concurrent.ConcurrentHashMap

/**
 * UI text in the languages of the Kolektyv hub site (32 European languages). Texts live in
 * `messages/KolektyvBundle[_<code>].properties` (UTF-8); the base file is English, a missing key falls back to it.
 *
 * Language: the setting of the plugin ([CollectiveSettings.language]); `auto` takes the language of the system
 * (JVM default locale) when it is in [LANGUAGES], else English. No IDE-internal localization API is used.
 *
 * Placeholders are `{0}`, `{1}`… replaced literally (no [java.text.MessageFormat]: apostrophes in translations,
 * as in «з'єднання» or «l'IDE», stay as they are).
 */
object I18n {
    const val BUNDLE = "messages.KolektyvBundle"
    const val AUTO = "auto"

    /** Code → native name, in the order of the hub site menu. */
    val LANGUAGES: List<Pair<String, String>> = listOf(
        "uk" to "Українська", "en" to "English", "de" to "Deutsch", "fr" to "Français", "es" to "Español",
        "it" to "Italiano", "pt" to "Português", "nl" to "Nederlands", "pl" to "Polski", "cs" to "Čeština",
        "sk" to "Slovenčina", "sl" to "Slovenščina", "hr" to "Hrvatski", "bs" to "Bosanski", "sr" to "Српски",
        "mk" to "Македонски", "sq" to "Shqip", "bg" to "Български", "ro" to "Română", "hu" to "Magyar",
        "el" to "Ελληνικά", "sv" to "Svenska", "da" to "Dansk", "nb" to "Norsk bokmål", "fi" to "Suomi",
        "is" to "Íslenska", "et" to "Eesti", "lv" to "Latviešu", "lt" to "Lietuvių", "ga" to "Gaeilge",
        "mt" to "Malti", "ca" to "Català",
    )

    private val codes = LANGUAGES.map { it.first }.toSet()

    /** Set by tests: a fixed language without the IDE application. */
    @Volatile
    var override: String? = null

    private val bundles = ConcurrentHashMap<String, ResourceBundle>()

    fun supported(code: String?): Boolean = code != null && code in codes

    /** The language of the system, mapped to a supported code (Norwegian `no` / `nn` → `nb`), else English. */
    fun systemLanguage(locale: Locale = Locale.getDefault()): String {
        val code = when (val l = locale.language.lowercase()) {
            "no", "nn" -> "nb"
            else -> l
        }
        return if (supported(code)) code else "en"
    }

    /** The language in use now. */
    fun language(): String {
        override?.let { return it }
        val chosen = if (ApplicationManager.getApplication() != null) {
            runCatching { CollectiveSettings.getInstance().language }.getOrNull()
        } else null
        return if (chosen != null && chosen != AUTO && supported(chosen)) chosen else systemLanguage()
    }

    fun message(key: String, vararg params: Any?): String = format(text(language(), key), params)

    /** The text of [key] in [code]; English when the language has no such key. */
    fun text(code: String, key: String): String = try {
        bundle(code).getString(key)
    } catch (_: MissingResourceException) {
        key
    }

    private val placeholder = Regex("""\{(\d+)}""")

    /** One pass over [pattern]: a value that itself contains `{1}` is never substituted again. */
    internal fun format(pattern: String, params: Array<out Any?>): String =
        placeholder.replace(pattern) { m ->
            val i = m.groupValues[1].toIntOrNull()
            if (i != null && i < params.size) params[i]?.toString() ?: "" else m.value
        }

    private fun bundle(code: String): ResourceBundle = bundles.getOrPut(code) {
        // base file (English) is the parent: a key missing in a language falls back to it; no fallback to the
        // JVM default locale, so «en» never turns into the system language
        ResourceBundle.getBundle(
            BUNDLE, if (code == "en") Locale.ROOT else Locale.forLanguageTag(code), I18n::class.java.classLoader,
            ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES),
        )
    }
}
