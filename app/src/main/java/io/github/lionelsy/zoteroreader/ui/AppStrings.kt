package io.github.lionelsy.zoteroreader.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings

/**
 * [AppStrings] for a Composable that has to hand text to non-Composable code (a copy object or a
 * pure helper that takes an [AppStrings] parameter).
 *
 * Text the Composable shows itself keeps using `stringResource(R.string.…)`; call this only to
 * pass an instance along. It is re-created when the context or the configuration (locale) changes,
 * and it is cheap because [ResourceAppStrings] is a bare wrapper.
 */
@Composable
fun rememberAppStrings(): AppStrings {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) { ResourceAppStrings(context.resources) }
}
