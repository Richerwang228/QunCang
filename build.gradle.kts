import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.androidx.room) apply false
    id("org.cyclonedx.bom") version "3.3.0" apply false
}

val requiredTdlibLicenses = mapOf(
    "META-INF/LICENSE-TDLIB.txt" to "Boost Software License",
    "META-INF/LICENSE-OPENSSL-3.5.txt" to "Apache License",
    "META-INF/LICENSE-LLVM-LIBCXX.txt" to "LLVM Exceptions",
)

fun verifyLicenseContent(name: String, bytes: ByteArray) {
    check(bytes.isNotEmpty()) { "$name is empty" }
    val expectedMarker = requiredTdlibLicenses.getValue(name)
    check(bytes.toString(Charsets.UTF_8).contains(expectedMarker)) {
        "$name doesn't contain the expected license marker: $expectedMarker"
    }
}

fun verifyLicensesInArchive(archive: File) {
    check(archive.isFile) { "Missing archive: $archive" }
    ZipFile(archive).use { zip ->
        requiredTdlibLicenses.forEach { (name, _) ->
            val entry = zip.getEntry(name) ?: error("$archive is missing $name")
            verifyLicenseContent(name, zip.getInputStream(entry).use { it.readBytes() })
        }
    }
}

fun verifyLicensesInAar(aar: File) {
    check(aar.isFile) { "Missing AAR: $aar" }
    ZipFile(aar).use { zip ->
        val classesJar = zip.getEntry("classes.jar") ?: error("$aar is missing classes.jar")
        val found = mutableMapOf<String, ByteArray>()
        ZipInputStream(zip.getInputStream(classesJar).buffered()).use { nestedZip ->
            var entry = nestedZip.nextEntry
            while (entry != null) {
                if (entry.name in requiredTdlibLicenses) {
                    found[entry.name] = nestedZip.readBytes()
                }
                nestedZip.closeEntry()
                entry = nestedZip.nextEntry
            }
        }
        requiredTdlibLicenses.forEach { (name, _) ->
            verifyLicenseContent(name, found[name] ?: error("$aar classes.jar is missing $name"))
        }
    }
}

fun finalSignedReleaseApk(): File {
    val releaseDirectory = layout.projectDirectory.dir("app/build/outputs/apk/release").asFile
    val candidates = releaseDirectory.listFiles()
        .orEmpty()
        .filter { it.isFile && it.extension == "apk" && !it.name.contains("unsigned") }
    check(candidates.size == 1) {
        "Expected exactly one final signed Release APK in $releaseDirectory, found: " +
            candidates.joinToString { it.name }.ifBlank { "none" } +
            ". Configure keystore.properties and run :app:assembleRelease."
    }
    return candidates.single()
}

val verifyTdlibRuntimeLicenses by tasks.registering {
    group = "verification"
    description = "Verifies native-runtime licenses inside the release AAR classes.jar."
    dependsOn(":tdlib-runtime:assembleRelease")
    val aar = layout.projectDirectory.file(
        "tdlib-runtime/build/outputs/aar/tdlib-runtime-release.aar",
    )
    inputs.file(aar)
    doLast { verifyLicensesInAar(aar.asFile) }
}

val verifyDebugApkTdlibLicenses by tasks.registering {
    group = "verification"
    description = "Verifies native-runtime licenses inside the assembled debug APK."
    dependsOn(":app:assembleDebug")
    val apk = layout.projectDirectory.file("app/build/outputs/apk/debug/app-debug.apk")
    inputs.file(apk)
    doLast { verifyLicensesInArchive(apk.asFile) }
}

val verifyReleaseApkTdlibLicenses by tasks.registering {
    group = "verification"
    description = "Verifies native-runtime licenses inside the assembled release APK."
    dependsOn(":app:assembleRelease")
    doLast { verifyLicensesInArchive(finalSignedReleaseApk()) }
}

val verifyTdlibLicensePackaging by tasks.registering {
    group = "verification"
    description = "Verifies license packaging in the TDLib release AAR and debug application APK."
    dependsOn(verifyTdlibRuntimeLicenses, verifyDebugApkTdlibLicenses)
}

tasks.register("verifyAll") {
    group = "verification"
    description = "Runs every JVM/Android unit test, debug lint check, and debug APK assembly."

    dependsOn(
        verifyTdlibLicensePackaging,
        ":core-export:testDebugUnitTest",
        ":core-export:lintDebug",
        ":core-storage:testDebugUnitTest",
        ":core-storage:lintDebug",
        ":core-telegram-api:testDebugUnitTest",
        ":core-telegram-api:lintDebug",
        ":app:testDebugUnitTest",
        ":core-integrity:testDebugUnitTest",
        ":core-jobs:testDebugUnitTest",
        ":core-telegram-tdlib:testDebugUnitTest",
        ":app:lintDebug",
        ":core-integrity:lintDebug",
        ":core-jobs:lintDebug",
        ":core-telegram-tdlib:lintDebug",
        ":tdlib-runtime:lintRelease",
        ":tdlib-runtime:assembleRelease",
        ":app:assembleDebug",
    )
}
