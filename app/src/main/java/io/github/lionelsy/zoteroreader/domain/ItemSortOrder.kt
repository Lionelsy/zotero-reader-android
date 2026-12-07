package io.github.lionelsy.zoteroreader.domain

import io.github.lionelsy.zoteroreader.R

/**
 * The order the item list is shown in. Persisted by name, so the preferences layer can read it
 * without depending on the UI package; [DATE_ADDED_DESC] is the default when nothing usable is
 * stored.
 */
enum class ItemSortOrder {
    DATE_ADDED_DESC,
    YEAR_DESC,
    TITLE_ASC;

    fun label(strings: AppStrings): String = when (this) {
        DATE_ADDED_DESC -> strings[R.string.viewmodel_sort_date_added]
        YEAR_DESC -> strings[R.string.viewmodel_sort_year_desc]
        TITLE_ASC -> strings[R.string.viewmodel_sort_title_asc]
    }
}
