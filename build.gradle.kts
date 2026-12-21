buildscript {
    repositories {
        google()
        mavenCentral()
    }
    // Version catalog accessors aren't available in buildscript {}: keep these versions in sync
    // with the "Security-hardened versions" block in gradle/libs.versions.toml. Netty is the one
    // deliberate exception (see below).
    configurations.all {
        resolutionStrategy {
            eachDependency {
                if (requested.group == "org.bouncycastle" && (requested.name.startsWith("bcprov-jdk") || requested.name.startsWith("bcpkix-jdk") || requested.name.startsWith("bcutil-jdk"))) {
                    val artifact = if (requested.name.startsWith("bcprov")) "bcprov-jdk18on" else if (requested.name.startsWith("bcpkix")) "bcpkix-jdk18on" else "bcutil-jdk18on"
                    val version = "1.87"
                    useTarget("org.bouncycastle:$artifact:$version")
                }
                // Intentionally NOT the catalog's `netty` version (4.2.x). This pins the build
                // classpath (AGP and its tooling), which requests Netty 4.1.x: patch it within
                // the 4.1 line rather than move the build tools onto another minor release.
                // When bumping, keep this on the latest 4.1.x patch release.
                if (requested.group == "io.netty" && requested.version != null && requested.version!!.startsWith("4.1.")) {
                    useVersion("4.1.142.Final")
                }
                if (requested.group == "org.jdom" && requested.name == "jdom2") {
                    useVersion("2.0.6.1")
                }
                if (requested.group == "com.google.guava" && requested.name == "guava") {
                    useVersion("33.8.0-jre")
                    because("CVE-2026-102554: crafted CompactHashMap/CompactHashSet serialization " +
                            "streams allocate up to ~4 GB on deserialization (GHSA-xxph-c9ww-hj94)")
                }
                // AGP pulls commons-lang3 (via com.android.tools:repository -> commons-compress)
                // and jose4j (via bundletool) into the build classpath at vulnerable versions.
                if (requested.group == "org.apache.commons" && requested.name == "commons-lang3") {
                    useVersion("3.22.0")
                    because("CVE-2025-48924: uncontrolled recursion DoS in ClassUtils.getClass")
                }
                if (requested.group == "org.bitbucket.b_c" && requested.name == "jose4j") {
                    useVersion("0.9.7")
                    because("CVE-2024-29371: DoS via compressed JWE content")
                }
            }
        }
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    // The three Kotlin plugin versions float with the `kotlinVersion` Gradle property
    // (default 2.5.0 in gradle.properties). settings.gradle.kts declares them in
    // pluginManagement.plugins { }, and -PkotlinVersion overrides the property for a
    // build that has to run on another Kotlin release. Pinning an explicit version here
    // would bypass that default and break the override, so they must stay version-less.
    id("org.jetbrains.kotlin.android") apply false
    id("org.jetbrains.kotlin.plugin.compose") apply false
    id("org.jetbrains.kotlin.plugin.serialization") apply false
    alias(libs.plugins.hilt.android) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.aboutlibraries.android) apply false
}
