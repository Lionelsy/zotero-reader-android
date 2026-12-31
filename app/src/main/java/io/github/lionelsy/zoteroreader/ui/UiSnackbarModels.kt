package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckFailure
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo

sealed interface ZoteroKeyValidationUiState {
    data object Idle : ZoteroKeyValidationUiState
    /**
     * Work is in flight and the button is busy. [label] is what the button says: verifying a Key
     * and storing a confirmed account switch are both reported as what they actually are.
     * [accountSwitch] is true only while a confirmed switch is waiting or storing its Key, so a
     * reader that does not show [label] can still tell the two apart.
     */
    data class Validating(
        val label: String,
        val accountSwitch: Boolean = false
    ) : ZoteroKeyValidationUiState
    /**
     * The Key is valid but belongs to another Zotero account than the configured one. Nothing has
     * been saved and the library is intact; [keyInfo] is held only until the user confirms the
     * switch ([MainViewModel.confirmZoteroAccountSwitch]) or cancels it
     * ([MainViewModel.cancelZoteroAccountSwitch]).
     *
     * [currentUserId] / [currentUsername] are the account the confirmation names as the one being
     * replaced. The consent given for them is only honoured while that is still the configured
     * account, so it can never clear the local data of an account the user was not told about.
     */
    data class AwaitingAccountSwitchConfirmation(
        val keyInfo: ZoteroKeyInfo,
        val currentUserId: String,
        val currentUsername: String?
    ) : ZoteroKeyValidationUiState
    data class Success(
        val userId: String,
        val username: String,
        val canReadLibrary: Boolean,
        val canReadNotes: Boolean,
        val hasWriteAccess: Boolean,
        val readOnlyVerified: Boolean
    ) : ZoteroKeyValidationUiState
    data class Error(val message: String) : ZoteroKeyValidationUiState
}

/**
 * What the Settings card says about the manual update check. The check runs only on an explicit
 * tap, and this state is held in memory only:
 * nothing is persisted, and a new process starts at [Idle].
 */
sealed interface UpdateCheckUiState {
    /** No check has run in this process. */
    data object Idle : UpdateCheckUiState

    data object Checking : UpdateCheckUiState

    data class UpToDate(val version: String) : UpdateCheckUiState

    data class Available(val version: String, val releasePageUrl: String) : UpdateCheckUiState

    data class Failed(val reason: AppUpdateCheckFailure, val detail: String) : UpdateCheckUiState
}

/**
 * Snackbar payload with an optional action. Plain [String] feedback still goes through
 * [MainViewModel.emitSnackbar]; actionable feedback (e.g. "retry sync") uses the same channel so
 * MainScreen owns a single SnackbarHost and action callbacks always run on the main dispatcher.
 *
 * Localizable messages carry structured [content] and are resolved in the language active when
 * displayed; the [message] constructor keeps literal callers unchanged.
 */
data class UiSnackbar(
    val content: SnackbarContent,
    val actionLabel: String? = null,
    val action: (() -> Unit)? = null,
    /** Stays on screen until dismissed: a result that must be read, not glanced at. */
    val persistent: Boolean = false,
    /**
     * A report the user has to see: it goes ahead of other waiting messages and stays until
     * dismissed. Set it together with [persistent], which is what the timing rule reads.
     */
    val mustRead: Boolean = false,
    /** Messages sharing a topic can be withdrawn together once they are out of date. */
    val topic: String? = null
) {
    constructor(
        message: String,
        actionLabel: String? = null,
        action: (() -> Unit)? = null,
        persistent: Boolean = false,
        mustRead: Boolean = false,
        topic: String? = null
    ) : this(
        content = SnackbarContent.Literal(message),
        actionLabel = actionLabel,
        action = action,
        persistent = persistent,
        mustRead = mustRead,
        topic = topic
    )

    /**
     * Text of a literal message. Structured content has no language-independent text; resolve it
     * with [snackbarPresentation] instead, so the display language is always respected.
     */
    val message: String
        get() = when (val payload = content) {
            is SnackbarContent.Literal -> payload.text
            is SnackbarContent.CacheNotice -> error(
                "Structured snackbar content must be resolved in the display language"
            )
        }
}

/** Topic of the "finishing OneDrive sign-in" message, withdrawn once the sign-in has a result. */
internal const val OAUTH_PROCESSING_TOPIC = "oauth-processing"

/** Topic of the over-limit prefetch prompt, withdrawn when a library reset or new prefetch starts. */
internal const val PREFETCH_LIMIT_PROMPT_TOPIC = "prefetch-limit-prompt"
internal const val BATCH_CONFIRM_DEBOUNCE_MS = 1_000L

/** Longer than this is not read within the short snackbar duration, in any language. */
const val SNACKBAR_LONG_MESSAGE_CHARACTERS = 120

/** How long a snackbar stays on screen. */
enum class SnackbarTiming {
    /** About four seconds. */
    SHORT,

    /** About ten seconds. */
    LONG,

    /** Until the user dismisses it. */
    UNTIL_DISMISSED
}

/**
 * Pure, so the rule is unit-tested. A [UiSnackbar.persistent] message stays until dismissed. A
 * message with an action to tap, or a text too long to read in four seconds (more than
 * [SNACKBAR_LONG_MESSAGE_CHARACTERS] characters, or more than one line), gets the long duration.
 * The length rule matters most in English, where the same notice is several times longer than
 * the Chinese one.
 */
fun snackbarTiming(message: UiSnackbar, text: String = message.message): SnackbarTiming = when {
    message.persistent -> SnackbarTiming.UNTIL_DISMISSED
    message.actionLabel != null ||
        text.length > SNACKBAR_LONG_MESSAGE_CHARACTERS ||
        text.indexOf('\n') >= 0 -> SnackbarTiming.LONG
    else -> SnackbarTiming.SHORT
}
