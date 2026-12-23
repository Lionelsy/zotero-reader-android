package io.github.lionelsy.zoteroreader.testutil

/**
 * A Throwable whose class is not public, exposed from a package other than the production
 * reflection rule's package. `Class.getMethod` still finds the public accessor, but invoking it
 * from the production rule is denied, which pins the fail-safe catch in production
 * `SecretFailureRules.readIntMember`.
 */
private class HiddenThrowableCode : RuntimeException() {
    fun getErrorCode(): Int = 21
}

/** Returns the non-public Throwable instance without exposing its class to callers. */
fun hiddenThrowableCode(): Throwable = HiddenThrowableCode()
