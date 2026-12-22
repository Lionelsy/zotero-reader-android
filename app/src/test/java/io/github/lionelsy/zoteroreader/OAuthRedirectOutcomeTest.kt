package io.github.lionelsy.zoteroreader

import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Behaviour of the OAuth redirect activity's decision helper: a callback is only submitted when
 * its classification is clean and the intent shape/session checks pass; only a missing/expired
 * session inside a recent sign-in attempt is surfaced to the user; foreign or forged intents are
 * dropped silently without consuming or replacing the pending session.
 */
class OAuthRedirectOutcomeTest {

    private val actionView = "android.intent.action.VIEW"
    private val scheme = "zoterood"
    private val host = "oauth"
    private val path = "/callback"
    private val now = 10_000_000L
    private val recentAttempt = now - 1_000L

    private fun decide(
        rejection: OAuthCallbackRejection? = null,
        action: String? = actionView,
        scheme: String? = this.scheme,
        host: String? = this.host,
        path: String? = this.path,
        hasActiveSession: Boolean = true,
        attemptAtMillis: Long = 0L,
        submit: () -> Boolean = { error("callback must not be submitted") }
    ): OAuthRedirectOutcome = resolveOAuthRedirectOutcome(
        rejection = rejection,
        action = action,
        scheme = scheme,
        host = host,
        path = path,
        hasActiveSession = hasActiveSession,
        attemptAtMillis = attemptAtMillis,
        nowMillis = now,
        submitCallback = submit
    )

    @Test
    fun validCallbackWithActiveSessionIsSubmittedOnce() {
        var submissions = 0
        val outcome = decide(submit = { submissions++; true })
        assertEquals(OAuthRedirectOutcome.Accepted, outcome)
        assertEquals(1, submissions)
    }

    @Test
    fun refusedSubmissionFinishesWithoutRejectionOrBreadcrumb() {
        var submissions = 0
        val outcome = decide(submit = { submissions++; false })
        assertEquals(OAuthRedirectOutcome.RefusedCallback, outcome)
        assertEquals(1, submissions)
    }

    @Test
    fun invalidShapeOrMissingSessionDropsWithoutSubmitting() {
        assertEquals(OAuthRedirectOutcome.Dropped(null), decide(action = "android.intent.action.SEND"))
        assertEquals(OAuthRedirectOutcome.Dropped(null), decide(scheme = "https"))
        assertEquals(OAuthRedirectOutcome.Dropped(null), decide(host = "example.com"))
        assertEquals(OAuthRedirectOutcome.Dropped(null), decide(path = "/other"))
        assertEquals(OAuthRedirectOutcome.Dropped(null), decide(hasActiveSession = false))
    }

    @Test
    fun missingOrExpiredSessionInsideARealAttemptIsExplained() {
        assertEquals(
            OAuthRedirectOutcome.Rejected(OAuthCallbackRejection.NO_SESSION),
            decide(rejection = OAuthCallbackRejection.NO_SESSION, attemptAtMillis = recentAttempt)
        )
        assertEquals(
            OAuthRedirectOutcome.Rejected(OAuthCallbackRejection.EXPIRED),
            decide(rejection = OAuthCallbackRejection.EXPIRED, attemptAtMillis = recentAttempt)
        )
    }

    @Test
    fun missingOrExpiredSessionOutsideTheAttemptWindowIsDropped() {
        assertEquals(
            OAuthRedirectOutcome.Dropped(OAuthCallbackRejection.NO_SESSION),
            decide(rejection = OAuthCallbackRejection.NO_SESSION, attemptAtMillis = 0L)
        )
        assertEquals(
            OAuthRedirectOutcome.Dropped(OAuthCallbackRejection.EXPIRED),
            decide(
                rejection = OAuthCallbackRejection.EXPIRED,
                attemptAtMillis = now - 16L * 60L * 1_000L
            )
        )
    }

    @Test
    fun forgedOrForeignCallbacksAreDroppedEvenDuringARealAttempt() {
        var submitted = false
        assertEquals(
            OAuthRedirectOutcome.Dropped(OAuthCallbackRejection.STATE_MISMATCH),
            decide(
                rejection = OAuthCallbackRejection.STATE_MISMATCH,
                attemptAtMillis = recentAttempt,
                submit = { submitted = true; true }
            )
        )
        assertEquals(
            OAuthRedirectOutcome.Dropped(OAuthCallbackRejection.NOT_OUR_CALLBACK),
            decide(
                rejection = OAuthCallbackRejection.NOT_OUR_CALLBACK,
                attemptAtMillis = recentAttempt,
                submit = { submitted = true; true }
            )
        )
        assertFalse(submitted)
    }
}
