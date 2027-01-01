# ProGuard rules applied only to the minifiedDebug app APK for the local smoke run.
#
# The androidTest APK shares runtime libraries with the app APK instead of packaging
# its own copy, while the test runner, JUnit tests and Room test helpers call library
# APIs that production code never touches. Without these keeps R8 shrinks those APIs
# out of the app APK even though the instrumentation APK still links against them.
# Apart from the targeted test seams listed below, the app's own classes and the
# rest of the runtime classpath stay shrunk; release does not use this file.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.room.** { *; }
-keep class androidx.core.view.WindowInsetsControllerCompat { *; }
-keep class com.google.gson.** { *; }

# Test-only constructors and accessors on app types that the instrumentation tests
# call directly (for example default-argument overloads).
-keep class io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload { *; }
-keep class io.github.lionelsy.zoteroreader.data.backup.OneDriveConfigBackup { *; }
-keep class io.github.lionelsy.zoteroreader.data.backup.PreferencesConfigBackup { *; }
-keep class io.github.lionelsy.zoteroreader.data.backup.ZoteroConfigBackup { *; }
-keep class io.github.lionelsy.zoteroreader.data.db.AppDatabase$Companion { *; }
-keep class io.github.lionelsy.zoteroreader.data.db.AttachmentWithAnnotations { *; }
-keep class io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails { *; }
-keep class io.github.lionelsy.zoteroreader.data.db.ItemListRow { *; }
-keep class io.github.lionelsy.zoteroreader.data.db.LibraryDao { *; }
-keep class io.github.lionelsy.zoteroreader.data.prefs.AppPreferences { *; }
-keep class io.github.lionelsy.zoteroreader.data.prefs.ContainerDestruction { *; }
-keep class io.github.lionelsy.zoteroreader.data.prefs.ImportCredentialSnapshot { *; }
-keep class io.github.lionelsy.zoteroreader.data.prefs.KeystoreSecretMigrationTarget { *; }
-keep class io.github.lionelsy.zoteroreader.data.prefs.LegacyMigrationResult { *; }
-keep class io.github.lionelsy.zoteroreader.data.prefs.LegacySecretMigration { *; }
-keep class io.github.lionelsy.zoteroreader.data.prefs.SecretBatchCommitOutcome { *; }
-keep class io.github.lionelsy.zoteroreader.data.prefs.SecretWipeResult { *; }
-keep class io.github.lionelsy.zoteroreader.ui.MainViewModel { *; }
-keep class io.github.lionelsy.zoteroreader.ui.MainViewModelRuntimeServices { *; }
-keep class io.github.lionelsy.zoteroreader.ui.UiSnackbar { *; }
