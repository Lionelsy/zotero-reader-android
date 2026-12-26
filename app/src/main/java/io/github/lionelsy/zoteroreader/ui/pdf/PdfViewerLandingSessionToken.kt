package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.UUID

/**
 * Carrier of the reading-session token for the reader's page-transfer landing (only this one
 * random UUID; no sensitive data, renderer or page state).
 *
 * Lifetime follows the host Activity's ViewModelStore:
 * - configuration recreation (dark mode / font scale / locale / density, not swallowed by the
 *   manifest): the ViewModelStore survives -> same instance -> same token;
 * - non-configuration destroy (back/swipe finish, a stopped Activity reclaimed by the system,
 *   etc.): the ViewModelStore is cleared -> new instance -> new token;
 * - process death: new process -> new instance -> new token.
 *
 * Therefore the `rememberSaveable` pendingPageTransfer only resumes within the same reading
 * session, and a stale saved value from another session or a dead process is rejected instead of
 * landing a fresh open on the wrong page. pendingPageTransfer itself is not hoisted into the
 * ViewModel (it stays in the composition's rememberSaveable state).
 */
internal class PdfViewerLandingSessionToken : ViewModel() {
    internal val token: String = UUID.randomUUID().toString()

    internal companion object {
        /** Explicit factory: constructs this class directly, no reflective default factory (R8 friendly). */
        internal val factory = viewModelFactory {
            initializer { PdfViewerLandingSessionToken() }
        }
    }
}
