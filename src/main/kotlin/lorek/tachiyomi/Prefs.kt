package lorek.tachiyomi

import android.app.Application
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.TwoStatePreference
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.sourcePreferences
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import lorek.tachiyomi.rpc.Field
import lorek.tachiyomi.rpc.Option
import lorek.tachiyomi.rpc.json
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Prefs turns the preferences of an extension into fields of Lorek's
 * settings form, and writes their values back. A setting "pref.<key>" is
 * the preference <key> of every source of the extension. The sources of an
 * extension, one per language, often end their keys with "_<lang>": the
 * setting leaves that out, and so holds for all of them.
 */
object Prefs {
    private val logger = KotlinLogging.logger {}
    const val PREFIX = "pref."

    /** fields are the preferences of the sources, as fields. */
    fun fields(sources: List<CatalogueSource>): List<Field> =
        sources
            .filterIsInstance<ConfigurableSource>()
            .flatMap { s -> screen(s).mapNotNull { p -> p.key?.let { field(p, stem(it, s)) } } }
            .distinctBy { it.key }

    /**
     * apply writes the preferences in settings to every source, and clears
     * those left unset, so that their defaults apply.
     */
    fun apply(
        sources: List<CatalogueSource>,
        settings: Map<String, String>,
    ) {
        for (s in sources.filterIsInstance<ConfigurableSource>()) {
            val prefs = s.sourcePreferences()
            for (p in screen(s)) {
                val key = p.key ?: continue
                val v = settings[PREFIX + stem(key, s)]
                try {
                    if (v == null) {
                        prefs.edit().remove(key).apply()
                        continue
                    }
                    val value: Any =
                        when (p) {
                            is TwoStatePreference -> v == "true"
                            is MultiSelectListPreference -> json.parseToJsonElement(v).jsonArray.map { it.jsonPrimitive.content }.toSet()
                            else -> v
                        }
                    if (p.callChangeListener(value)) p.saveNewValue(value)
                } catch (e: Exception) {
                    logger.warn { "Preference $key of ${s.name}: ${e.message}" }
                }
            }
        }
    }

    /** stem is key without the language of s. */
    private fun stem(
        key: String,
        s: ConfigurableSource,
    ): String {
        val lang = (s as? CatalogueSource)?.lang ?: return key
        return key.removeSuffix("_$lang").ifEmpty { key }
    }

    private fun screen(s: ConfigurableSource): List<Preference> {
        val screen = PreferenceScreen(Injekt.get<Application>())
        screen.sharedPreferences = s.sourcePreferences()
        s.setupPreferenceScreen(screen)
        return screen.preferences
    }

    private fun field(
        p: Preference,
        key: String,
    ): Field? {
        val label = p.title?.toString()?.takeIf { it.isNotBlank() } ?: key
        val summary = p.summary?.toString()?.takeIf { it.isNotBlank() && "%s" !in it }
        return when (p) {
            is TwoStatePreference -> {
                Field(PREFIX + key, label, "bool", default = (p.defaultValue as? Boolean ?: false).toString(), help = summary)
            }

            is ListPreference -> {
                Field(PREFIX + key, label, "select", default = p.defaultValue as? String, options = options(p.entries, p.entryValues), help = summary)
            }

            is MultiSelectListPreference -> {
                val default = (p.defaultValue as? Set<*>)?.map { JsonPrimitive(it.toString()) }?.let { JsonArray(it).toString() }
                Field(PREFIX + key, label, "multiselect", default = default, options = options(p.entries, p.entryValues), help = summary)
            }

            is EditTextPreference -> {
                val help = listOfNotNull(summary, p.dialogMessage?.toString()?.takeIf { it.isNotBlank() && it != summary }).joinToString("\n").ifEmpty { null }
                Field(PREFIX + key, label, "text", default = p.defaultValue as? String, help = help)
            }

            else -> {
                null
            }
        }
    }

    private fun options(
        entries: Array<CharSequence>?,
        values: Array<CharSequence>?,
    ): List<Option> =
        values.orEmpty().mapIndexed { i, v ->
            Option(v.toString(), entries?.getOrNull(i)?.toString() ?: v.toString())
        }
}
