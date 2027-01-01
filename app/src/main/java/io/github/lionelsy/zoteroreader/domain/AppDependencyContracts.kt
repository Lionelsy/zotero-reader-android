package io.github.lionelsy.zoteroreader.domain

import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences

/**
 * Read-only leaf contracts of [AppDependencies]. Every interface carries exactly one member of the
 * application dependency container with its original name and type; [AppDependencies] is their
 * pure union. Members must stay abstract: a default derived from another member would, for
 * `: AppDependencies by app` stand-ins, resolve against the delegation target instead of the
 * stand-in's override.
 */
interface AppDatabaseSource {
    val database: AppDatabase
}

interface AppPreferencesSource {
    val prefs: AppPreferences
}

interface AppStringsSource {
    /**
     * User-facing text for everything built without a Composable; follows the app's language
     * (the system language, or the per-app language picked in Settings on Android 13+).
     */
    val strings: AppStrings
}

interface ZoteroSyncSource {
    val zoteroSync: ZoteroSyncService
}

interface OneDriveAuthSource {
    val oneDriveAuth: OneDriveAuthService
}

interface OneDriveFileSource {
    val oneDriveFiles: OneDriveFileService
}

interface NoteImageSource {
    /** Local-only note image reader used by the note reader; never downloads or syncs. */
    val noteImages: NoteImageLocalService
}

interface PdfCacheSource {
    val pdfCache: PdfCacheService
}

interface ExternalOpenerSource {
    val externalOpener: ExternalPdfOpenerService
}
