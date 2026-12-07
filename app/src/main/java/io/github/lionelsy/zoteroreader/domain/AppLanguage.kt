package io.github.lionelsy.zoteroreader.domain

/**
 * The three choices of the Settings "App language" row.
 *
 * [tag] is the language tag the system stores in `LocaleManager.applicationLocales`; the empty
 * tag is "follow the system", which an empty locale list means and which is also what a fresh
 * install and Android 12 and below use. The mapping is pure so a JVM test can decide it without
 * a device or the Android 13 API.
 */
enum class AppLanguage(val tag: String) {
    SYSTEM(""),
    SIMPLIFIED_CHINESE("zh-CN"),
    ENGLISH("en");

    companion object {
        /**
         * Android 13, the first release with the per-app language API the row drives. Repeated
         * as a number so this file needs no `android.os.Build` and stays a plain JVM type.
         */
        const val MIN_SDK_FOR_IN_APP_CHOICE = 33

        /** Whether the row opens the picker on [sdkInt], or only explains why it cannot. */
        fun isSelectableOnSdk(sdkInt: Int): Boolean = sdkInt >= MIN_SDK_FOR_IN_APP_CHOICE

        /**
         * The option a stored language tag selects. `zh…` is Simplified Chinese and `en…` is
         * English; every other tag, and no tag at all, is "follow the system".
         */
        fun forTag(tag: String?): AppLanguage {
            val normalized = tag.orEmpty()
            return when {
                normalized.startsWith("zh", ignoreCase = true) -> SIMPLIFIED_CHINESE
                normalized.startsWith("en", ignoreCase = true) -> ENGLISH
                else -> SYSTEM
            }
        }

        /**
         * The option a stored locale list selects: its first (most preferred) tag decides.
         * `LocaleManager` returns one entry after a choice made here, and an empty list when the
         * app follows the system.
         */
        fun forTags(tags: List<String>): AppLanguage = forTag(tags.firstOrNull())
    }
}
