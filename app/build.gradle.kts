import org.gradle.api.tasks.PathSensitivity
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// --- Version -----------------------------------------------------------------
// version.properties at the project root is the single source of truth for
// versionCode/versionName. Increment rules: docs/releasing.md section 2.
// Keeping the values in a properties file lets release tooling read them without
// parsing a Kotlin script; build.gradle.kts itself must not declare literals.
val versionPropertiesFile = rootProject.file("version.properties")
if (!versionPropertiesFile.isFile) {
    throw GradleException(
        "Missing version.properties at ${versionPropertiesFile.path}. " +
            "It must define versionCode and versionName (see docs/releasing.md section 2)."
    )
}
val versionProperties = Properties().apply {
    versionPropertiesFile.inputStream().use { load(it) }
}
val appVersionCode = versionProperties.getProperty("versionCode")?.trim()?.toIntOrNull()
    ?: throw GradleException("version.properties: versionCode must be a decimal integer (e.g. 2).")
val appVersionName = versionProperties.getProperty("versionName")?.trim()?.takeIf { it.isNotEmpty() }
    ?: throw GradleException("version.properties: versionName must be a non-empty string (e.g. 1.0.1).")
if (appVersionCode <= 0) {
    throw GradleException("version.properties: versionCode must be greater than 0.")
}

// --- Optional release signing ------------------------------------------------
// keystore.properties lives at the project root and is gitignored (.gitignore:31).
// CI never has the file, so release builds stay unsigned there and release.yml keeps
// working. When the file exists, all four keys are required: a partial file fails the
// build instead of silently producing an unsigned APK. No secret is ever logged.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}
val releaseSigningConfigured = keystorePropertiesFile.isFile
val keystoreStoreFilePath = keystoreProperties.getProperty("storeFile")?.trim().orEmpty()
val keystoreStorePassword = keystoreProperties.getProperty("storePassword").orEmpty()
val keystoreKeyAlias = keystoreProperties.getProperty("keyAlias")?.trim().orEmpty()
val keystoreKeyPassword = keystoreProperties.getProperty("keyPassword").orEmpty()
val releaseStoreFile = if (releaseSigningConfigured) rootProject.file(keystoreStoreFilePath) else null
if (releaseSigningConfigured) {
    val missingKeystoreKeys = mutableListOf<String>()
    if (keystoreStoreFilePath.isEmpty()) missingKeystoreKeys += "storeFile"
    if (keystoreStorePassword.isBlank()) missingKeystoreKeys += "storePassword"
    if (keystoreKeyAlias.isEmpty()) missingKeystoreKeys += "keyAlias"
    if (keystoreKeyPassword.isBlank()) missingKeystoreKeys += "keyPassword"
    if (missingKeystoreKeys.isNotEmpty()) {
        throw GradleException(
            "keystore.properties is incomplete: missing or blank " +
                "${missingKeystoreKeys.joinToString(", ")}. Fill all four keys " +
                "(see keystore.properties.example) or delete the file to build an unsigned release APK."
        )
    }
    if (releaseStoreFile == null || !releaseStoreFile.isFile) {
        throw GradleException(
            "keystore.properties: storeFile does not exist: ${releaseStoreFile?.path ?: keystoreStoreFilePath}"
        )
    }
}

android {
    namespace = "io.github.lionelsy.zoteroreader"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "io.github.lionelsy.zoteroreader"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = keystoreStorePassword
                keyAlias = keystoreKeyAlias
                keyPassword = keystoreKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
        // Debug-signed, debuggable build with release-style shrinking and R8, used by smoke runs.
        create("minifiedDebug") {
            initWith(getByName("debug"))
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                "minified-debug-app-rules.pro"
            )
            // The smoke androidTest APK also runs R8 and needs test-only rules.
            testProguardFiles("minified-debug-test-rules.pro")
        }
    }

    // -PminifiedSmoke runs instrumentation tests against the minified debug variant.
    testBuildType = if (project.hasProperty("minifiedSmoke")) "minifiedDebug" else "debug"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    sourceSets {
        // Room's MigrationTestHelper reads schema JSON from instrumentation assets.
        // The KSP output directory stays app/schemas; it is only also mounted as androidTest assets.
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// MigratedResourceValuesTest freezes the Chinese value of every resource. A deliberate wording
// change brings its fixture along: -PrewriteI18nFixtures rewrites the fixtures from the current
// resources (see CONTRIBUTING.md, 界面文案); nothing else reads that property.
//
// Several JVM tests read repository files directly through java.io.File instead of classpath
// resources: resource XML, production sources, privacy/license texts, i18n fixtures, contracts,
// workflows and schemas. Gradle does not know about those reads unless they are declared inputs,
// so a wording change in strings_*.xml could leave :app:testDebugUnitTest UP-TO-DATE and skip the
// checks ("中文资源修改可能绕过本地检查"). PathSensitivity.RELATIVE keeps the cache relocatable;
// only existing read-only sources are listed, never app/build output directories.
tasks.withType<Test>().configureEach {
    if (project.hasProperty("rewriteI18nFixtures")) {
        systemProperty("i18n.rewriteFixtures", "true")
    }
    inputs.files(
        fileTree("src/main/res") { include("values*/**") },
        file("src/main/java"),
        file("src/main/AndroidManifest.xml"),
        file("src/main/assets"),
        file("src/test/resources/i18n"),
        file("schemas"),
        rootProject.file("PRIVACY.md"),
        rootProject.file("LICENSE"),
        rootProject.file("NOTICE"),
        rootProject.file("third_party/licenses"),
        rootProject.file("version.properties"),
        rootProject.file(".github/workflows"),
        rootProject.file("docs/decisions.md"),
        rootProject.file("app/build.gradle.kts"),
        rootProject.file("docker-build.sh"),
        rootProject.file("docker/Dockerfile")
    )
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("jvmUnitTestDirectFileInputs")
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // Core AndroidX & Lifecycle
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.window:window:1.3.0")

    // Jetpack Compose BOM 2024.12.01
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.material3:material3-window-size-class:1.3.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Room 2.6.1 + KSP
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Network & Serialization
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-kotlinx-serialization:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Browser Custom Tabs (OAuth PKCE) & Security Crypto
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Unit Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("androidx.room:room-testing:2.6.1")
    // Real SQLite execution for migration tests (Robolectric/Android SQLite is unavailable on
    // the plain JVM test classpath). Desktop SQLite is not a byte-for-byte substitute for
    // Android SQLite, but it catches SQL syntax/backfill errors and validates FTS4 output.
    testImplementation("org.xerial:sqlite-jdbc:3.45.3.0")

    // Instrumented Testing (androidTest)
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    // Version comes from the Compose BOM 2024.12.01 (ui-test-junit4 1.7.6).
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Must match room-runtime/room-ktx above; reads schemas from androidTest assets.
    androidTestImplementation("androidx.room:room-testing:2.6.1")
}
