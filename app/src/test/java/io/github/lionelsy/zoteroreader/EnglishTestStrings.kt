package io.github.lionelsy.zoteroreader

import io.github.lionelsy.zoteroreader.domain.AppStrings
import java.io.File
import java.util.Locale

/**
 * [AppStrings] over `app/src/main/res/values-en`, for the tests that must see the English side: an
 * English `one` form, or a wording that depends on the language.
 *
 * [ResourceFileAppStrings] reads the default (Chinese) directory and always picks the Chinese
 * plural rule (`other`). This wrapper points it at the English directory and applies the English
 * rule in [plural]: 1 selects `one`, every other count `other`, as `Resources.getQuantityString`
 * does on an English device.
 */
class EnglishTestStrings(
    private val base: ResourceFileAppStrings = ResourceFileAppStrings(valuesDir = englishValuesDir())
) : AppStrings {

    override fun get(id: Int): String = base.get(id)

    override fun format(id: Int, vararg args: Any?): String = base.format(id, *args)

    override fun plural(id: Int, count: Int, vararg args: Any?): String {
        val name = pluralNames[id] ?: error("0x${Integer.toHexString(id)} is not an R.plurals id")
        val quantity = if (count == 1) "one" else "other"
        val text = base.pluralForms(name)[quantity]
            ?: error("R.plurals.$name has no \"$quantity\" form in values-en")
        return String.format(Locale.ROOT, text, *args)
    }

    /** Text of the quantity forms of one English `<plurals>`, so a test can pin both forms. */
    internal fun pluralText(name: String): Map<String, String> = base.pluralForms(name)

    /** `name` to decoded text of every English `<string>`. */
    internal fun stringByName(): Map<String, String> = base.stringByName()

    companion object {
        private val pluralNames: Map<Int, String> =
            R.plurals::class.java.fields.associate { field -> field.getInt(null) to field.name }

        /** The English resource directory, relative to the working directory Gradle gives a unit test. */
        private fun englishValuesDir(): File =
            sequenceOf(File("src/main/res/values-en"), File("app/src/main/res/values-en"))
                .firstOrNull { it.isDirectory }
                ?: error(
                    "app/src/main/res/values-en not found from the working directory " +
                        "(${System.getProperty("user.dir")}); run the test through Gradle"
                )
    }
}
