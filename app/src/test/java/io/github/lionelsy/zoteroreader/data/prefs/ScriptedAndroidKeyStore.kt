package io.github.lionelsy.zoteroreader.data.prefs

import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.ProviderException
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration

/**
 * Scriptable stand-in for the `AndroidKeyStore` JCA provider used by the credential-resilience
 * JVM tests.
 *
 * A [Provider.Service] creates a fresh [KeyStoreSpi] instance for every
 * `KeyStore.getInstance("AndroidKeyStore")` call, so all scripted state lives in this object and
 * the SPI only forwards to it. Tests script the behaviour AOSP exhibits on different API levels
 * (aliases whose `containsAlias` answer lies, `getKey` throwing or returning a non-AES key,
 * `deleteEntry` returning normally without deleting, and so on) and inspect the recorded calls to
 * prove the production code no longer relies on `containsAlias` and never skips a verification.
 */
internal object ScriptedAndroidKeyStore {
    const val PROVIDER_NAME = "ScriptedAndroidKeyStoreProvider"
    const val ALIAS_PRIMARY = NEW_SECRET_KEY_ALIAS
    const val ALIAS_ROTATION = NEW_SECRET_KEY_ALIAS + "_rotation"

    /** Alias to key entries; a present entry models an alias that `getKey` returns. */
    val keys: MutableMap<String, Key> = LinkedHashMap()

    /** Aliases reported by `containsAlias` unless overridden; kept in sync with [keys]. */
    val aliases: MutableSet<String> = LinkedHashSet()

    /** Per-alias `containsAlias` overrides: `false` models a false negative, `true` a false positive. */
    val containsAliasOverrides: MutableMap<String, Boolean> = LinkedHashMap()

    @Volatile
    var containsAliasFailure: Throwable? = null

    @Volatile
    var getKeyFailure: Throwable? = null

    /**
     * How many upcoming `getKey` calls throw [getKeyFailure]: `-1` throws on every call, `0`
     * never throws, and a positive value counts down once per thrown call.
     */
    @Volatile
    var getKeyFailuresRemaining: Int = -1

    /** When true, `getKey` throws [getKeyFailure] for an alias that has no key entry. */
    @Volatile
    var getKeyThrowsWhenAliasAbsent: Boolean = false

    @Volatile
    var deleteEntryFailure: Throwable? = null

    /** Same counting convention as [getKeyFailuresRemaining], for `deleteEntry`. */
    @Volatile
    var deleteEntryFailuresRemaining: Int = -1

    /** When false, `deleteEntry` returns normally but leaves the alias and its key in place. */
    @Volatile
    var deleteEntryRemovesKey: Boolean = true

    @Volatile
    var loadFailure: Throwable? = null

    val getKeyCalls: MutableList<String> = ArrayList()
    val containsAliasCalls: MutableList<String> = ArrayList()
    val deleteEntryCalls: MutableList<String> = ArrayList()

    /** Ordered trace of alias operations: `getKey:<alias>`, `containsAlias:<alias>`, `deleteEntry:<alias>`. */
    val aliasEvents: MutableList<String> = ArrayList()

    @Volatile
    var loadCalls: Int = 0

    fun addKey(alias: String, key: Key) {
        keys[alias] = key
        aliases.add(alias)
    }

    fun addAliasOnly(alias: String) {
        aliases.add(alias)
    }

    fun reset() {
        keys.clear()
        aliases.clear()
        containsAliasOverrides.clear()
        containsAliasFailure = null
        getKeyFailure = null
        getKeyFailuresRemaining = -1
        getKeyThrowsWhenAliasAbsent = false
        deleteEntryFailure = null
        deleteEntryFailuresRemaining = -1
        deleteEntryRemovesKey = true
        loadFailure = null
        getKeyCalls.clear()
        containsAliasCalls.clear()
        deleteEntryCalls.clear()
        aliasEvents.clear()
        loadCalls = 0
    }

    fun register(): Provider {
        val provider = ScriptedAndroidKeyStoreProvider()
        Security.removeProvider(provider.name)
        Security.addProvider(provider)
        return provider
    }

    fun unregister(provider: Provider) {
        Security.removeProvider(provider.name)
    }
}

/** SPI backing [ScriptedAndroidKeyStore]; forwards every operation to the scripted state. */
class ScriptedAndroidKeyStoreSpi : KeyStoreSpi() {
    override fun engineGetKey(alias: String?, password: CharArray?): Key? {
        val target = alias ?: return null
        ScriptedAndroidKeyStore.getKeyCalls += target
        ScriptedAndroidKeyStore.aliasEvents += "getKey:$target"
        val failure = ScriptedAndroidKeyStore.getKeyFailure
        if (failure != null && ScriptedAndroidKeyStore.getKeyFailuresRemaining != 0) {
            val remaining = ScriptedAndroidKeyStore.getKeyFailuresRemaining
            if (remaining > 0) ScriptedAndroidKeyStore.getKeyFailuresRemaining = remaining - 1
            throw failure
        }
        if (ScriptedAndroidKeyStore.getKeyThrowsWhenAliasAbsent && target !in ScriptedAndroidKeyStore.keys) {
            throw failure ?: ProviderException("No key for alias $target")
        }
        return ScriptedAndroidKeyStore.keys[target]
    }

    override fun engineContainsAlias(alias: String?): Boolean {
        val target = alias ?: return false
        ScriptedAndroidKeyStore.containsAliasCalls += target
        ScriptedAndroidKeyStore.aliasEvents += "containsAlias:$target"
        ScriptedAndroidKeyStore.containsAliasFailure?.let { throw it }
        ScriptedAndroidKeyStore.containsAliasOverrides[target]?.let { return it }
        return target in ScriptedAndroidKeyStore.aliases || target in ScriptedAndroidKeyStore.keys
    }

    override fun engineDeleteEntry(alias: String?) {
        val target = alias ?: return
        ScriptedAndroidKeyStore.deleteEntryCalls += target
        ScriptedAndroidKeyStore.aliasEvents += "deleteEntry:$target"
        val failure = ScriptedAndroidKeyStore.deleteEntryFailure
        if (failure != null && ScriptedAndroidKeyStore.deleteEntryFailuresRemaining != 0) {
            val remaining = ScriptedAndroidKeyStore.deleteEntryFailuresRemaining
            if (remaining > 0) ScriptedAndroidKeyStore.deleteEntryFailuresRemaining = remaining - 1
            throw failure
        }
        if (ScriptedAndroidKeyStore.deleteEntryRemovesKey) {
            ScriptedAndroidKeyStore.keys.remove(target)
            ScriptedAndroidKeyStore.aliases.remove(target)
        }
    }

    override fun engineAliases(): Enumeration<String> {
        val all = LinkedHashSet<String>()
        all.addAll(ScriptedAndroidKeyStore.aliases)
        all.addAll(ScriptedAndroidKeyStore.keys.keys)
        return Collections.enumeration(all)
    }

    override fun engineSize(): Int {
        val all = LinkedHashSet<String>()
        all.addAll(ScriptedAndroidKeyStore.aliases)
        all.addAll(ScriptedAndroidKeyStore.keys.keys)
        return all.size
    }

    override fun engineIsKeyEntry(alias: String?): Boolean =
        alias != null && ScriptedAndroidKeyStore.keys.containsKey(alias)

    override fun engineIsCertificateEntry(alias: String?): Boolean = false

    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null

    override fun engineGetCertificate(alias: String?): Certificate? = null

    override fun engineGetCreationDate(alias: String?): Date? = null

    override fun engineGetCertificateAlias(cert: Certificate?): String? = null

    override fun engineSetKeyEntry(
        alias: String?,
        key: Key?,
        password: CharArray?,
        chain: Array<Certificate>?
    ) {
        throw UnsupportedOperationException("The scripted keystore does not accept key entries")
    }

    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<Certificate>?) {
        throw UnsupportedOperationException("The scripted keystore does not accept key entries")
    }

    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) {
        throw UnsupportedOperationException("The scripted keystore does not accept certificates")
    }

    override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit

    override fun engineStore(param: KeyStore.LoadStoreParameter?) = Unit

    override fun engineLoad(stream: InputStream?, password: CharArray?) {
        ScriptedAndroidKeyStore.loadCalls++
        ScriptedAndroidKeyStore.loadFailure?.let { throw it }
    }

    override fun engineLoad(param: KeyStore.LoadStoreParameter?) {
        ScriptedAndroidKeyStore.loadCalls++
        ScriptedAndroidKeyStore.loadFailure?.let { throw it }
    }
}

/** JCA provider registering [ScriptedAndroidKeyStoreSpi] as `KeyStore.AndroidKeyStore`. */
class ScriptedAndroidKeyStoreProvider : Provider(
    ScriptedAndroidKeyStore.PROVIDER_NAME,
    1.0,
    "Scripted AndroidKeyStore provider for credential resilience tests"
) {
    init {
        put("KeyStore.AndroidKeyStore", ScriptedAndroidKeyStoreSpi::class.java.name)
    }
}
