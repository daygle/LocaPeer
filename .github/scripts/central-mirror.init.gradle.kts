// Google's copy of Maven Central, tried before the repositories the build declares. Maven
// Central limits downloads per address, and a runner over the limit gets 429 however often it
// tries, which failed the CodeQL scan on a library that wasn't cached yet. What the copy doesn't
// have yet, such as a release from today, still comes from Maven Central.
// https://storage-download.googleapis.com/maven-central/index.html
fun ArtifactRepository.exceptGoogleOnly() = content {
    excludeGroupByRegex("androidx(\\..*)?")
    excludeGroupByRegex("com\\.android(\\..*)?")
}

fun RepositoryHandler.centralMirror() = maven("https://maven-central.storage-download.googleapis.com/maven2/") {
    name = "CentralMirror"
    exceptGoogleOnly()
}

// Plugins also come from the plugin portal. It goes before Maven Central too, which would
// otherwise be asked first for plugins that only the portal has.
fun RepositoryHandler.pluginMirrors() {
    centralMirror()
    gradlePluginPortal { exceptGoogleOnly() }
}

beforeSettings {
    pluginManagement.repositories.pluginMirrors()
    dependencyResolutionManagement.repositories.centralMirror()
}

// The buildscript block in build.gradle.kts has its own repositories.
rootProject {
    buildscript.repositories.pluginMirrors()
}
