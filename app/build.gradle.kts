import java.io.ByteArrayOutputStream
import javax.inject.Inject
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.serialization")
    // Generates R.raw.aboutlibraries for each variant from the dependencies that variant ships,
    // with their licence texts: the About screen's Open Source Licences list reads it.
    alias(libs.plugins.aboutlibraries.android)
}

kotlin {
    // The build runs on JDK 25 (the current LTS) - see gradle/gradle-daemon-jvm.properties
    // and the JDKs the workflows set up. This picks the compiler JDK, not the output
    // format: jvmTarget below keeps the bytecode on 21, matching compileOptions, so D8
    // still accepts it and the app keeps running on the same Android versions.
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        // Any Kotlin compiler warning (deprecations, unchecked casts, unused values...)
        // fails the build, matching lint's warningsAsErrors.
        //
        // `val _ = ...` marks a deliberately ignored result for Kotlin 2.5's return-value
        // checker and is stable from 2.5. The CodeQL scan builds with an older compiler via
        // -PkotlinVersion, because its extractor lags Kotlin releases: there the feature is
        // switched on with an internal flag, which itself warns, so warnings stay warnings in
        // that build only. Every other build uses the gradle.properties version and is strict.
        val (major, minor) = providers.gradleProperty("kotlinVersion").get()
            .split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val olderCompiler = major < 2 || (major == 2 && minor < 5)
        allWarningsAsErrors = !olderCompiler
        if (olderCompiler) freeCompilerArgs.add("-XXLanguage:+UnnamedLocalVariables")
    }
}

// Release signing. Android Studio's "Generate Signed APK/Bundle" wizard injects the keystore
// interactively, which can't happen on CI, so the release variant reads the same keystore from
// Gradle properties (or LOCAPEER_* environment variables) instead - see
// .github/workflows/android-release.yml. When any value is missing the release variant simply
// stays unsigned: local `assembleRelease` still works, and the Android Studio wizard keeps
// injecting its own signing config as before.
val releaseKeystoreFile = providers.gradleProperty("locapeerKeystoreFile").orNull
    ?: System.getenv("LOCAPEER_KEYSTORE_FILE").orEmpty()
val releaseKeystorePassword = providers.gradleProperty("locapeerKeystorePassword").orNull
    ?: System.getenv("LOCAPEER_KEYSTORE_PASSWORD").orEmpty()
val releaseKeyAlias = providers.gradleProperty("locapeerKeyAlias").orNull
    ?: System.getenv("LOCAPEER_KEY_ALIAS").orEmpty()
val releaseKeyPassword = providers.gradleProperty("locapeerKeyPassword").orNull
    ?: System.getenv("LOCAPEER_KEY_PASSWORD").orEmpty()
val hasReleaseSigning = listOf(releaseKeystoreFile, releaseKeystorePassword, releaseKeyAlias, releaseKeyPassword)
    .all { it.isNotBlank() }

/** The latest release tag this checkout is built on (v1.1.99), or "" without git or tags. */
abstract class LatestReleaseTag : ValueSource<String, LatestReleaseTag.Params> {
    interface Params : ValueSourceParameters {
        val rootDir: DirectoryProperty
    }

    @get:Inject
    abstract val execOperations: ExecOperations

    override fun obtain(): String = try {
        val out = ByteArrayOutputStream()
        val result = execOperations.exec {
            workingDir(parameters.rootDir)
            commandLine("git", "describe", "--tags", "--abbrev=0", "--match", "v[0-9]*.[0-9]*.[0-9]*")
            standardOutput = out
            errorOutput = ByteArrayOutputStream()
            isIgnoreExitValue = true
        }
        if (result.exitValue == 0) out.toString().trim() else ""
    } catch (_: Exception) {
        "" // git is not installed, or not on the PATH Android Studio runs with
    }
}

// The app's version comes from the release tags, so no file has to be edited for a release: the
// release workflow passes the version it is releasing as -PappVersionName, and every other build
// has that of the latest tag. A checkout without tags (CI's shallow clone) gets 0.0.1.
val appVersionName: String = providers.gradleProperty("appVersionName").orNull
    ?: providers.of(LatestReleaseTag::class) { parameters.rootDir = rootProject.layout.projectDirectory }
        .get().removePrefix("v").ifEmpty { "0.0.1" }

// versionCode = major*1000000 + minor*1000 + patch, with minor and patch each 0-999, so codes
// keep increasing. Earlier releases used major*10000 + minor*100 + patch, whose codes are all lower.
val appVersionCode: Int = run {
    val semVer = requireNotNull(Regex("^(\\d+)\\.(\\d+)\\.(\\d+)$").matchEntire(appVersionName)) {
        "The app version must be MAJOR.MINOR.PATCH (got \"$appVersionName\")"
    }
    // groupValues[0] is the whole match; captures start at [1].
    val (major, minor, patch) = semVer.groupValues.drop(1).map { it.toInt() }
    require(minor <= 999 && patch <= 999) {
        "Minor and patch must each be 0-999 for the versionCode scheme (got \"$appVersionName\")"
    }
    major * 1_000_000 + minor * 1000 + patch
}

android {
    namespace = "com.locapeer"
    // API 37.2: Compose 1.13 (BOM 2026.12) needs 37.1+ to compile against. compileSdk only
    // changes which APIs are visible at build time; targetSdk stays 37.
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.locapeer"
        minSdk = 26
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    lint {
        // Translation coverage is enforced: every shipped locale must translate every base
        // string.
        //
        // The plural-quantity checks stay off: the quantity set lint demands comes from its
        // bundled CLDR data, which added categories (e.g. "many" for es/it/pt) that a
        // correct one/other translation cannot satisfy, so plural forms are reviewed by
        // hand instead of failing the build.
        disable += "ImpliedQuantity"
        disable += "MissingQuantity"
        // Timber's lint jar arrives transitively, but the app logs with android.util.Log
        // and doesn't depend on Timber.
        disable += "LogNotTimber"
        // Outdated-dependency checks are reported but can't fail the build: with
        // warningsAsErrors every new upstream release would otherwise break CI overnight.
        informational += "GradleDependency"
        informational += "AndroidGradlePluginVersion"
        informational += "NewerVersionAvailable"

        // Fail the build on any remaining lint warning, not just errors. CI runs lint
        // before building, so a release can never ship with an open warning.
        abortOnError = true
        warningsAsErrors = true
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                // Absolute on CI; relative paths resolve against this module directory.
                storeFile = file(releaseKeystoreFile)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            ndk {
                debugSymbolLevel = "FULL"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // The app has its own language picker (AppCompat per-app locales over 50 locales), so a
    // bundle has to carry every language in the base APK: Play serves language splits for the
    // *device* locale, and a language switched to in-app would simply not be installed.
    // Lint's AppBundleLocaleChanges check requires this once the app resolves its own locale
    // contexts at runtime - see com.locapeer.util.AppLocale.
    bundle {
        language {
            enableSplit = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        // Let JVM unit tests touch stubbed android.* APIs (e.g. Log) without crashing
        unitTests.isReturnDefaultValues = true
        // AboutScreenScreenshotTest inflates the real localized resources and draws them with
        // Robolectric's native graphics backend, so unit tests need the merged debug resources.
        unitTests.isIncludeAndroidResources = true
        // The screenshot test verifies against the golden PNGs in app/src/test/screenshots by
        // default, so CI's existing testDebugUnitTest step catches a row-layout regression.
        // Re-record them with -Proborazzi.test.record=true after an intended layout change.
        val recordScreenshots =
            providers.gradleProperty("roborazzi.test.record").getOrElse("false").toBoolean()
        unitTests.all {
            // Robolectric's native graphics runtime loads its library with System.load, which
            // JDK 24+ reports as a restricted method and warns will be blocked in a future
            // release. Granting native access to the unnamed module keeps the screenshot tests
            // working once that happens and removes the warning from every test run.
            it.jvmArgs("--enable-native-access=ALL-UNNAMED")
            // PlayStoreTextTest reads these, so a changed text must run the tests again.
            it.inputs.files(rootProject.fileTree("play-store") { include("**/*.txt") })
                .withPathSensitivity(PathSensitivity.RELATIVE)
            it.systemProperty("roborazzi.test.record", recordScreenshots.toString())
            it.systemProperty("roborazzi.test.verify", (!recordScreenshots).toString())
        }
    }

    // Room writes KSP-exported schema JSONs to app/schemas/ at build time. The instrumented
    // MigrationTest needs those files inside the test APK's assets/ folder so
    // MigrationTestHelper.createDatabase(name, version) can replay an exact historical
    // schema before running migrations forward - otherwise the tests fail with
    // FileNotFoundException for com.locapeer.data.AppDatabase/{N}.json.
    sourceSets {
        named("androidTest") {
            assets.directories.add("schemas")
        }
        // UnreadIndexMigrationTest (a JVM test) builds its "old" database from the exported
        // schema JSON and compares the migrated indices with the new version's JSON, so the
        // unit tests read the same files the instrumented MigrationTest does.
        named("test") {
            resources.directories.add("schemas")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            // Silence "Unable to strip" warnings for pre-stripped 3rd party libs
            keepDebugSymbols += "**/libandroidx.graphics.path.so"
            keepDebugSymbols += "**/libdatastore_shared_counter.so"
            keepDebugSymbols += "**/libimage_processing_util_jni.so"
            keepDebugSymbols += "**/libmaplibre.so"
            keepDebugSymbols += "**/libsecp256k1-jni.so"
            keepDebugSymbols += "**/libsqlcipher.so"
            keepDebugSymbols += "**/libsurface_util_jni.so"
        }
        resources {
            excludes += "META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "mozilla/public-suffix-list.txt"
        }
    }
}

hilt {
    enableAggregatingTask = true
}

ksp {
    // Room writes a JSON snapshot of each schema version here on build.
    // Commit them: migrations are written and tested against these files.
    arg("room.schemaLocation", "${layout.projectDirectory.dir("schemas").asFile.path}")
}

// Lint checks dependencies declared in the version catalog. A test-only version
// bump can leave the application classpath unchanged, so include the catalog
// itself when deciding whether to reuse analysis and report output.
val lintVersionCatalog = rootProject.layout.projectDirectory.file("gradle/libs.versions.toml")
tasks.configureEach {
    if (name.startsWith("lintAnalyze") || name.startsWith("lintReport")) {
        inputs.file(lintVersionCatalog)
            .withPropertyName("lintVersionCatalog")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

// Both build types export the same canonical schema JSON, because the app has no flavors and
// the database is identical in debug and release. With org.gradle.parallel=true the two KSP
// tasks can export a NEW version at the same time, and Room truncates <version>.json before
// filling it, so the other task can read it back empty and fail with
// "JsonDecodingException: Expected start of the object '{', but had 'EOF'" (this is what broke
// the first clean build of version 18). Sequence the exports instead of forking the schema
// history into per-variant directories: the second task simply finds the file the first wrote.
tasks.configureEach {
    if (name == "kspReleaseKotlin") mustRunAfter("kspDebugKotlin")
}

dependencies {
    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.material)
    implementation(libs.compose.material.icons.extended)

    // Core AndroidX & Lifecycle
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)

    // Navigation & DI
    implementation(libs.androidx.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    // Hilt's processors read Kotlin class metadata with kotlin-metadata-jvm, which only reads
    // metadata up to one Kotlin version past its own. Keep it at the compiler's version so a
    // Kotlin bump does not outrun what the newest Hilt release bundles.
    ksp("org.jetbrains.kotlin:kotlin-metadata-jvm:${providers.gradleProperty("kotlinVersion").get()}")

    // Room
    implementation(libs.room.runtime)
    implementation(libs.sqlcipher.android)
    ksp(libs.room.compiler)

    // Networking & Crypto
    implementation(libs.okhttp)
    implementation(libs.secp256k1)
    implementation(libs.bcprov)

    // Location, Maps, QR, Camera
    implementation(libs.play.services.location)
    implementation(libs.maplibre.android)
    // CameraX runs the camera pipeline; ZXing core decodes the frames on-device.
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.androidx.biometric)
    implementation(libs.accompanist.permissions)
    implementation(libs.aboutlibraries.compose.m3)
    // Optional tips on the Support screen.
    implementation(libs.play.billing.ktx)

    // Kotlin Utilities
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Security Hardening
    constraints {
        implementation(libs.netty.codec.http2) { because("CVE-2023-44487") }
        implementation(libs.jdom2) { because("CVE-2021-33813") }
        implementation(libs.httpclient) { because("CVE-2020-13956") }
        implementation(libs.jose4j) { because("CVE-2023-31582, CVE-2024-29371") }
        implementation(libs.commons.lang3) { because("CVE-2025-48924") }
        implementation(libs.bcpkix) { because("Security fixes in latest Bouncy Castle") }
        // bcprov itself is a direct dependency above, so it needs no constraint here.
        implementation(libs.bcutil)
    }

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.secp256k1.jvm)
    testImplementation(libs.mockito.core)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.androidx.test.junit)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    // Supplies the host activity createComposeRule() launches inside Robolectric.
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.room.testing)
}

// Global resolution strategy to align versions and swap vulnerable artifact lines.
// Versions come from the catalog's "Security-hardened versions" block so they can't drift.
val pinnedBouncyCastle = libs.versions.bouncycastle.get()
val pinnedGuava = libs.versions.guava.get()
val pinnedNetty = libs.versions.netty.get()
val pinnedJdom2 = libs.versions.jdom2.get()
val pinnedHttpclient = libs.versions.httpclient.get()
val pinnedJose4j = libs.versions.jose4j.get()
val pinnedCommonsLang3 = libs.versions.commonsLang3.get()
configurations.all {
    resolutionStrategy {
        eachDependency {
            // Force all Bouncy Castle artifacts to the jdk18on line and latest version
            if (requested.group == "org.bouncycastle" && (requested.name.startsWith("bcprov-jdk") || requested.name.startsWith("bcpkix-jdk") || requested.name.startsWith("bcutil-jdk"))) {
                val artifact = if (requested.name.startsWith("bcprov")) "bcprov-jdk18on" else if (requested.name.startsWith("bcpkix")) "bcpkix-jdk18on" else "bcutil-jdk18on"
                useTarget("org.bouncycastle:$artifact:$pinnedBouncyCastle")
                because("Consolidate on maintained jdk18on artifact line and patch critical vulnerabilities")
            }
            // Force the patched Guava release (the Hilt/Dagger compiler chain resolves
            // 33.6.0-jre, inside the CVE-2026-102554 affected range).
            // Annotation-processing classpath only, but forced so nothing anywhere in the
            // graph resolves it unpatched.
            if (requested.group == "com.google.guava" && requested.name == "guava") {
                useVersion(pinnedGuava)
                because("CVE-2026-102554: crafted CompactHashMap/CompactHashSet serialization " +
                        "streams allocate up to ~4 GB on deserialization (GHSA-xxph-c9ww-hj94)")
            }
            // Align all Netty modules to a safe version
            if (requested.group == "io.netty" && requested.version != null && requested.version!!.startsWith("4.1.")) {
                useVersion(pinnedNetty)
                because("Apply security patches for HTTP/2 Rapid Reset and other vulnerabilities")
            }
            // Force latest versions for other vulnerable components
            if (requested.group == "org.jdom" && requested.name == "jdom2") {
                useVersion(pinnedJdom2)
            }
            if (requested.group == "org.apache.httpcomponents" && requested.name == "httpclient") {
                useVersion(pinnedHttpclient)
            }
            if (requested.group == "org.bitbucket.b_c" && requested.name == "jose4j") {
                useVersion(pinnedJose4j)
            }
            if (requested.group == "org.apache.commons" && requested.name == "commons-lang3") {
                useVersion(pinnedCommonsLang3)
            }
        }
    }
}
