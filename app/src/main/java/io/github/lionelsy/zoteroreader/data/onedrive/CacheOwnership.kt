package io.github.lionelsy.zoteroreader.data.onedrive
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.CancellationException
import java.io.File; import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files; import java.nio.file.StandardCopyOption
import java.security.MessageDigest
fun interface CacheOwnershipChecker { fun allows(file: File, keyDirectory: File, recordedCachePath: String?): Boolean }
internal object CacheOwnership {
    const val MARKER_FILE_NAME = ".cache_owner"; const val TEMP_MARKER_FILE_NAME = ".cache_owner.tmp"
    fun isOwnershipMarker(file: File): Boolean =
        file.name == MARKER_FILE_NAME || file.name == TEMP_MARKER_FILE_NAME
    fun currentToken(prefs: AppPreferences): String? {
        val userId = prefs.zoteroUserId?.trim().orEmpty()
        if (userId.isEmpty()) return null
        val tag = MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }
        return "v1:$tag:${prefs.cacheGeneration.coerceAtLeast(0L)}"
    }
    fun rule(prefs: AppPreferences): CacheOwnershipChecker {
        val token = currentToken(prefs) ?: return CacheOwnershipChecker { _, _, _ -> true }
        val generation = prefs.cacheGeneration.coerceAtLeast(0L)
        return CacheOwnershipChecker { file, keyDirectory, recordedCachePath ->
            val marker = File(keyDirectory, MARKER_FILE_NAME)
            if (marker.isFile) {
                val stored = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull()
                stored != null && stored == token
            } else if (generation > 0L) false
            else recordedCachePath != null && sameFile(recordedCachePath, file)
        }
    }
    fun ensureMarker(keyDirectory: File, prefs: AppPreferences) {
        val token = currentToken(prefs) ?: return
        val marker = File(keyDirectory, MARKER_FILE_NAME)
        val existing = runCatching { if (marker.isFile) marker.readText(Charsets.UTF_8).trim() else null }.getOrNull()
        if (existing == token) return
        val temp = File(keyDirectory, TEMP_MARKER_FILE_NAME)
        try {
            if (!keyDirectory.isDirectory && !keyDirectory.mkdirs()) throw IOException("could not record cache ownership")
            temp.writeText(token, Charsets.UTF_8)
            try { Files.move(temp.toPath(), marker.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(temp.toPath(), marker.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } catch (ce: CancellationException) { throw ce } catch (e: Error) { throw e } catch (_: Throwable) {
            runCatching { temp.delete() }; throw IOException("could not record cache ownership")
        }
    }
    private fun sameFile(recorded: String, file: File): Boolean {
        val recordedFile = File(recorded)
        return file.path == recordedFile.path ||
            runCatching { file.canonicalFile == recordedFile.canonicalFile }.getOrDefault(false)
    }
}
