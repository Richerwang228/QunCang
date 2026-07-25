import java.util.Properties
import java.util.zip.ZipFile
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import groovy.json.JsonSlurper
import org.gradle.api.artifacts.dsl.LockMode
import org.cyclonedx.Version
import org.cyclonedx.gradle.CyclonedxDirectTask
import org.cyclonedx.model.Component
import org.cyclonedx.parsers.JsonParser

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    id("org.cyclonedx.bom")
}

fun isReleaseSecretEnvironmentVariable(name: String): Boolean =
    name.startsWith("RELEASE_") ||
        name.startsWith("TELEGRAM_") ||
        name in setOf("KEYSTORE_PASSWORD", "KEY_PASSWORD", "STORE_PASSWORD")

fun ProcessBuilder.withSanitizedReleaseEnvironment(): ProcessBuilder = apply {
    environment().keys.removeIf(::isReleaseSecretEnvironmentVariable)
}

fun sha256Text(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

fun redactPublicR8Configuration(source: String, projectPath: String, userHome: String): String =
    source.lineSequence().joinToString("\n") { raw ->
        var line = raw.replace(projectPath, "<PROJECT_ROOT>").replace(userHome, "<USER_HOME>")
        listOf(
            Regex("(?i)(api[_-]?hash|storePassword|keyPassword)\\s*[=:]\\s*\\S+"),
            Regex("(?i)(TELEGRAM_API_HASH|RELEASE_(STORE|KEY)_PASSWORD)\\s*=\\s*\\S+"),
        ).forEach { pattern -> line = line.replace(pattern, "$1=<REDACTED>") }
        line = line.replace(
            Regex("(?<![<A-Za-z0-9_])/(?:Users|home|private|var|tmp|opt|Volumes|Applications|Library)/[^\\s,;]+"),
            "<ABSOLUTE_PATH>",
        )
        line.replace(Regex("[A-Za-z]:\\\\[^\\s,;]+"), "<ABSOLUTE_PATH>")
    } + "\n"

tasks.withType<Exec>().configureEach {
    doFirst {
        setEnvironment(environment.filterKeys { !isReleaseSecretEnvironmentVariable(it) })
    }
}

configurations.configureEach {
    if (name == "releaseRuntimeClasspath") {
        resolutionStrategy.activateDependencyLocking()
    }
}

dependencyLocking {
    lockMode.set(LockMode.STRICT)
}

tasks.named<CyclonedxDirectTask>("cyclonedxDirectBom") {
    includeConfigs.set(listOf("releaseRuntimeClasspath"))
    skipConfigs.set(emptyList())
    projectType.set(Component.Type.APPLICATION)
    componentGroup.set(providers.provider { checkNotNull(android.defaultConfig.applicationId) })
    componentName.set(providers.provider { checkNotNull(android.defaultConfig.applicationId) })
    componentVersion.set(providers.provider {
        "${checkNotNull(android.defaultConfig.versionName)}+${checkNotNull(android.defaultConfig.versionCode)}"
    })
    schemaVersion.set(Version.VERSION_16)
    jsonOutput.set(layout.buildDirectory.file("reports/sbom/application-jvm.cdx.json"))
    xmlOutput.unsetConvention()
    includeBomSerialNumber.set(false)
    includeBuildSystem.set(false)
    includeBuildEnvironment.set(false)
    includeMetadataResolution.set(false)
    includeLicenseText.set(false)
}

val telegramSecrets = Properties().apply {
    val secretsFile = rootProject.file("telegram-secrets.properties")
    if (secretsFile.isFile) secretsFile.reader(Charsets.UTF_8).use(::load)
}

fun telegramSecret(propertyName: String, environmentName: String): String =
    telegramSecrets.getProperty(propertyName)?.trim().orEmpty()
        .ifBlank { providers.environmentVariable(environmentName).orNull?.trim().orEmpty() }

fun buildConfigString(value: String): String =
    "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

val telegramApiId = telegramSecret("telegram.api_id", "TELEGRAM_API_ID").toIntOrNull() ?: 0
val telegramApiHash = telegramSecret("telegram.api_hash", "TELEGRAM_API_HASH")
val telegramCredentialsConfigured =
    telegramApiId > 0 && telegramApiHash.matches(Regex("^[0-9a-fA-F]{32}$"))

val releaseSigningPropertiesFile = providers.environmentVariable("RELEASE_KEYSTORE_PROPERTIES_FILE")
    .orNull
    ?.trim()
    ?.takeIf(String::isNotBlank)
    ?.let(::file)
    ?: rootProject.file("keystore.properties")
val releaseSigningProperties = Properties().apply {
    if (releaseSigningPropertiesFile.isFile) releaseSigningPropertiesFile.reader(Charsets.UTF_8).use(::load)
}

fun releaseSigningProperty(name: String, environmentName: String): String =
    releaseSigningProperties.getProperty(name)?.trim().orEmpty()
        .ifBlank { providers.environmentVariable(environmentName).orNull?.trim().orEmpty() }

val releaseStorePath = releaseSigningProperty("storeFile", "RELEASE_STORE_FILE")
val releaseStoreFile = releaseStorePath.takeIf(String::isNotBlank)?.let(::File)
val releaseStorePassword = releaseSigningProperty("storePassword", "RELEASE_STORE_PASSWORD")
val releaseKeyAlias = releaseSigningProperty("keyAlias", "RELEASE_KEY_ALIAS")
val releaseKeyPassword = releaseSigningProperty("keyPassword", "RELEASE_KEY_PASSWORD")
val releaseSigningConfigured =
    releaseStoreFile?.isAbsolute == true &&
        releaseStoreFile.isFile &&
        releaseStorePassword.isNotBlank() &&
        releaseKeyAlias.isNotBlank() &&
        releaseKeyPassword.isNotBlank()

fun <T> withReleasePasswordFiles(action: (File, File) -> T): T {
    val directory = layout.buildDirectory.dir("tmp/release-passwords").get().asFile
    directory.mkdirs()
    val storePass = Files.createTempFile(directory.toPath(), "store-", ".pass").toFile()
    val keyPass = Files.createTempFile(directory.toPath(), "key-", ".pass").toFile()
    try {
        listOf(storePass, keyPass).forEach {
            Files.setPosixFilePermissions(it.toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        storePass.writeText(releaseStorePassword, Charsets.UTF_8)
        keyPass.writeText(releaseKeyPassword, Charsets.UTF_8)
        return action(storePass, keyPass)
    } finally {
        Files.deleteIfExists(storePass.toPath())
        Files.deleteIfExists(keyPass.toPath())
    }
}

val validateReleaseConfiguration by tasks.registering {
    group = "verification"
    description = "Fails release packaging unless Telegram credentials and release signing are configured."
    doLast {
        check(telegramCredentialsConfigured) {
            "Release 构建已拒绝：Telegram API 凭据无效。api_id 必须是正整数，" +
                "api_hash 必须是恰好 32 位十六进制字符且不能使用模板占位值。请复制 " +
                "telegram-secrets.properties.example 为 telegram-secrets.properties，填入开发者自己的 " +
                "telegram.api_id/telegram.api_hash；也可使用 TELEGRAM_API_ID/TELEGRAM_API_HASH 环境变量。"
        }
        check(releaseSigningConfigured) {
            val reason = when {
                releaseStorePath.isBlank() ->
                    "${releaseSigningPropertiesFile.absolutePath} 不存在或 storeFile 为空"
                releaseStoreFile?.isAbsolute != true -> "storeFile 必须是仓库外的绝对路径：$releaseStorePath"
                !releaseStoreFile.isFile -> "storeFile 指向的密钥库不存在：$releaseStorePath"
                releaseStorePassword.isBlank() -> "storePassword 为空"
                releaseKeyAlias.isBlank() -> "keyAlias 为空"
                else -> "keyPassword 为空"
            }
            "Release 构建已拒绝：$reason。请复制 keystore.properties.example 为 " +
                "keystore.properties 并填入仓库外的永久 Release keystore。禁止回退使用 debug 签名。"
        }
    }
}

val releaseCertificateFile = rootProject.file("release-certificate.sha256")
val repositoryReleaseCertificateSha256 =
    releaseCertificateFile.takeIf(File::isFile)?.readText()?.trim()?.lowercase().orEmpty()
val propertyReleaseCertificateSha256 =
    providers.gradleProperty("releaseCertificateSha256").orNull?.trim()?.lowercase().orEmpty()
val environmentReleaseCertificateSha256 =
    providers.environmentVariable("RELEASE_CERTIFICATE_SHA256").orNull?.trim()?.lowercase().orEmpty()
val expectedReleaseCertificateSha256 = repositoryReleaseCertificateSha256
    .ifBlank { propertyReleaseCertificateSha256 }
    .ifBlank { environmentReleaseCertificateSha256 }
val configuredReleaseCertificatePins = listOf(
    repositoryReleaseCertificateSha256,
    propertyReleaseCertificateSha256,
    environmentReleaseCertificateSha256,
).filter(String::isNotBlank)
val releaseCertificateSourcesAgree = configuredReleaseCertificatePins.all {
    it == expectedReleaseCertificateSha256
}
val releaseCertificateExpectationConfigured =
    expectedReleaseCertificateSha256.matches(Regex("^[0-9a-f]{64}$")) &&
        configuredReleaseCertificatePins.all { it.matches(Regex("^[0-9a-f]{64}$")) } &&
        releaseCertificateSourcesAgree
val releaseMetadataFile = layout.buildDirectory.file("outputs/release/release-metadata.json")

val clearStaleReleaseMetadata by tasks.registering {
    group = "verification"
    description = "Removes metadata from a previous APK before a new formal verification starts."
    doLast {
        val staleMetadata = releaseMetadataFile.get().asFile
        check(!staleMetadata.exists() || staleMetadata.delete()) {
            "无法删除旧 Release metadata：${staleMetadata.absolutePath}"
        }
    }
}

val validateReleaseCertificateExpectation by tasks.registering {
    group = "verification"
    description = "Requires the pinned SHA-256 fingerprint of the expected Release signing certificate."
    dependsOn(clearStaleReleaseMetadata)
    doLast {
        check(releaseCertificateExpectationConfigured) {
            if (!releaseCertificateSourcesAgree) {
                "Release 构建已拒绝：Gradle property/环境变量中的证书指纹与 " +
                    "release-certificate.sha256 或彼此冲突。仓库指纹存在时不允许覆盖。"
            } else {
                "Release 构建已拒绝：缺少有效的预期签名证书 SHA-256。请创建非秘密文件 " +
                    "release-certificate.sha256（恰好 64 位十六进制），或在该文件尚不存在时设置 " +
                    "-PreleaseCertificateSha256/RELEASE_CERTIFICATE_SHA256。"
            }
        }
    }
}

// Every Release compilation/package route goes through this dependency; Debug
// remains independent and may still show its developer configuration screen.
validateReleaseConfiguration.configure {
    dependsOn(validateReleaseCertificateExpectation)
}

android {
    namespace = "com.wangzexiang.quncang"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.wangzexiang.quncang"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("int", "TELEGRAM_API_ID", telegramApiId.toString())
        buildConfigField("String", "TELEGRAM_API_HASH", buildConfigString(telegramApiHash))
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = false
            }
        }
    }

    buildTypes {
        debug {
            // x86_64 is retained only for local emulator verification.
            ndk {
                abiFilters += "x86_64"
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(project(":core-telegram-api"))
    implementation(project(":core-telegram-tdlib"))
    implementation(project(":core-integrity"))
    implementation(project(":core-jobs"))
    implementation(project(":core-storage"))
    implementation(project(":core-export"))

    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.coroutines.android)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.junit4)
    testImplementation(libs.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

tasks.configureEach {
    if (name == "preReleaseBuild") {
        dependsOn(validateReleaseConfiguration)
    }
    if (
        name != "validateReleaseConfiguration" &&
        (name.startsWith("assemble") || name.startsWith("bundle") || name.startsWith("package")) &&
        name.contains("Release", ignoreCase = true)
    ) {
        dependsOn(validateReleaseConfiguration)
    }
}

val verifyReleaseR8Outputs by tasks.registering {
    group = "verification"
    description = "Checks that the Release R8 mapping, usage, and effective configuration were retained."
    dependsOn("assembleRelease")
    doLast {
        val mappingDirectory = layout.buildDirectory.dir("outputs/mapping/release").get().asFile
        listOf("mapping.txt", "usage.txt", "configuration.txt").forEach { name ->
            val artifact = mappingDirectory.resolve(name)
            check(artifact.isFile && artifact.length() > 0L) {
                "Release R8 产物缺失或为空：${artifact.absolutePath}"
            }
        }
    }
}

val publicR8ConfigurationFile = layout.buildDirectory.file("outputs/release/public/r8-configuration-redacted.txt")
val generatePublicReleaseR8Configuration by tasks.registering {
    group = "verification"
    description = "Creates a path- and credential-redacted R8 configuration copy for public release evidence."
    dependsOn(verifyReleaseR8Outputs)
    inputs.file(layout.buildDirectory.file("outputs/mapping/release/configuration.txt"))
    inputs.property("redactionProjectPathSha256", sha256Text(rootProject.projectDir.absolutePath))
    inputs.property("redactionUserHomeSha256", sha256Text(System.getProperty("user.home")))
    inputs.property(
        "redactionSensitiveContextSha256",
        sha256Text(
            listOf(telegramApiHash, releaseStorePassword, releaseKeyPassword,
                releaseStoreFile?.absolutePath.orEmpty(), releaseSigningPropertiesFile.absolutePath)
                .joinToString("\u0000"),
        ),
    )
    outputs.file(publicR8ConfigurationFile)
    outputs.upToDateWhen { false }
    doLast {
        val source = layout.buildDirectory.file("outputs/mapping/release/configuration.txt").get().asFile
        val output = publicR8ConfigurationFile.get().asFile
        val projectPath = rootProject.projectDir.absolutePath
        val userHome = System.getProperty("user.home")
        val redacted = redactPublicR8Configuration(source.readText(Charsets.UTF_8), projectPath, userHome)
        output.parentFile.mkdirs()
        output.writeText(redacted, Charsets.UTF_8)
        check(output.isFile && output.length() > 0L) { "脱敏 R8 configuration 生成失败" }
        check(!output.readText().contains(projectPath) && !output.readText().contains(userHome)) {
            "脱敏 R8 configuration 仍包含本机绝对路径"
        }
        val published = output.readText(Charsets.UTF_8)
        val sensitiveValues = listOf(
            telegramApiHash, releaseStorePassword, releaseKeyPassword,
            releaseStoreFile?.absolutePath.orEmpty(), releaseSigningPropertiesFile.absolutePath,
        ).filter(String::isNotBlank)
        check(sensitiveValues.none(published::contains)) { "脱敏 R8 configuration 仍包含已知敏感值" }
        check(!Regex("(?<![<A-Za-z0-9_])/(?:Users|home|private|var|tmp|opt|Volumes|Applications|Library)/[^\\s,;]+").containsMatchIn(published)) {
            "脱敏 R8 configuration 仍包含通用 Unix 绝对路径"
        }
        check(!Regex("[A-Za-z]:\\\\[^\\s,;]+").containsMatchIn(published)) {
            "脱敏 R8 configuration 仍包含 Windows 绝对路径"
        }
    }
}

val testReleaseR8RedactionContract by tasks.registering {
    group = "verification"
    description = "Exercises generic Unix, volume, Windows, and credential redaction without Release outputs."
    doLast {
        val fixture = """
            -injars /opt/vendor/sdk.jar
            -libraryjars /Volumes/ReleaseDrive/android.jar
            -injars C:\\private\\vendor.jar
            api_hash=0123456789abcdef0123456789abcdef
            RELEASE_STORE_PASSWORD=do-not-print
        """.trimIndent()
        val redacted = redactPublicR8Configuration(fixture, "/project/not-in-fixture", "/home/not-in-fixture")
        check(listOf("/opt/", "/Volumes/", "C:\\private", "0123456789abcdef", "do-not-print").none(redacted::contains)) {
            "R8 redaction contract left an absolute path or credential in public output"
        }
        check(redacted.count { it == '\n' } >= 4) { "R8 redaction contract unexpectedly collapsed its output" }
    }
}

val testReleaseEnvironmentSanitizationContract by tasks.registering {
    group = "verification"
    description = "Checks that Release child-process environments cannot inherit supported secret variables."
    doLast {
        val process = ProcessBuilder("true")
        process.environment()["RELEASE_STORE_PASSWORD"] = "sentinel-store"
        process.environment()["RELEASE_KEY_PASSWORD"] = "sentinel-key"
        process.environment()["TELEGRAM_API_HASH"] = "sentinel-api"
        process.environment()["PATH"] = process.environment()["PATH"].orEmpty()
        process.withSanitizedReleaseEnvironment()
        check(process.environment().keys.none(::isReleaseSecretEnvironmentVariable)) {
            "Release child-process environment retained a secret variable"
        }
        check(process.environment().containsKey("PATH")) {
            "Release child-process environment sanitization removed benign variables"
        }
    }
}

// Read the current variant identity from the Android model. These values stay
// in sync when the final application id, version, or ABI policy is decided.
val expectedReleaseApplicationId = checkNotNull(android.defaultConfig.applicationId)
val expectedReleaseVersionCode = checkNotNull(android.defaultConfig.versionCode)
val expectedReleaseVersionName = checkNotNull(android.defaultConfig.versionName)
val expectedReleaseAbis = "arm64-v8a"
val expectedReleaseBuildToolsVersion = android.buildToolsVersion
val expectedReleaseMinSdk = 29
val expectedReleaseTargetSdk = 35
val releaseApksignerFile = androidComponents.sdkComponents.sdkDirectory.map {
    it.file("build-tools/$expectedReleaseBuildToolsVersion/apksigner")
}
check(expectedReleaseAbis.isNotBlank()) { "Release ABI set must not be empty" }
check(android.defaultConfig.minSdk == expectedReleaseMinSdk) {
    "Release minSdk policy drifted: expected $expectedReleaseMinSdk, found ${android.defaultConfig.minSdk}"
}
check(android.defaultConfig.targetSdk == expectedReleaseTargetSdk) {
    "Release targetSdk policy drifted: expected $expectedReleaseTargetSdk, found ${android.defaultConfig.targetSdk}"
}

val verifyLocalRelease by tasks.registering {
    group = "verification"
    description = "Builds and validates the final signed Release APK and writes release metadata."
    dependsOn(
        "assembleRelease",
        verifyReleaseR8Outputs,
        validateReleaseCertificateExpectation,
        rootProject.tasks.named("verifyReleaseApkTdlibLicenses"),
    )
    doLast {
        val verifier = rootProject.file("scripts/release/verify-release-apk.sh")
        check(verifier.isFile) { "发布验证脚本不存在：${verifier.absolutePath}" }
        val process = ProcessBuilder(
            "bash",
            verifier.absolutePath,
            layout.buildDirectory.dir("outputs/apk/release").get().asFile.absolutePath,
            releaseMetadataFile.get().asFile.absolutePath,
            expectedReleaseApplicationId,
            expectedReleaseVersionCode.toString(),
            expectedReleaseVersionName,
            expectedReleaseAbis,
            expectedReleaseCertificateSha256,
            expectedReleaseBuildToolsVersion,
            expectedReleaseMinSdk.toString(),
            expectedReleaseTargetSdk.toString(),
        )
            .withSanitizedReleaseEnvironment()
            .directory(rootProject.projectDir)
            .inheritIO()
            .start()
        check(process.waitFor() == 0) {
            "Release APK 验证失败；请查看上方 apksigner/zipalign/APK 结构错误。"
        }
    }
}

fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val verifyPreparedReleaseMetadata by tasks.registering {
    group = "verification"
    description = "Re-checks prepared metadata against the final APK after all Release verification."
    dependsOn(verifyLocalRelease)
    doLast {
        val metadataFile = releaseMetadataFile.get().asFile
        check(metadataFile.isFile) { "Release metadata 缺失：${metadataFile.absolutePath}" }
        @Suppress("UNCHECKED_CAST")
        val metadata = JsonSlurper().parse(metadataFile) as Map<String, Any?>
        val artifactName = metadata["artifact"] as? String ?: error("Release metadata 缺少 artifact")
        check(artifactName == File(artifactName).name) { "Release metadata artifact 必须是文件名" }
        val apk = layout.buildDirectory.dir("outputs/apk/release").get().asFile.resolve(artifactName)
        check(apk.isFile) { "Release metadata 指向的 APK 不存在：${apk.absolutePath}" }
        val recordedSha256 = metadata["apkSha256"] as? String
        check(recordedSha256?.matches(Regex("^[0-9a-f]{64}$")) == true) {
            "Release metadata apkSha256 无效"
        }
        check(apk.sha256() == recordedSha256) {
            "Release APK 在 metadata 生成后发生变化，SHA-256 不匹配"
        }
    }
}

val prepareLocalRelease by tasks.registering {
    group = "verification"
    description = "Single local entry point that builds, pins, verifies, and records a Release APK."
    dependsOn(verifyPreparedReleaseMetadata)
}

val supplyChainOutputDirectory = layout.buildDirectory.dir("outputs/release/sbom")
val packagedNativeInventoryFile = supplyChainOutputDirectory.map { it.file("packaged-native-libraries.json") }
val releaseBundleManifestFile = layout.buildDirectory.file("outputs/release/release-bundle-manifest.json")
val releaseBundleManifestSignatureFile = layout.buildDirectory.file("outputs/release/release-bundle-manifest.signed.jar")

val fetchProvenanceInputs by tasks.registering(Exec::class) {
    group = "verification"
    description = "Downloads only the pinned TDLib and OpenSSL source archives needed for release provenance."
    commandLine("bash", rootProject.file("scripts/tdlib/fetch-provenance-inputs.sh").absolutePath)
}

val generateSupplyChainEvidence by tasks.registering(Exec::class) {
    group = "verification"
    description = "Merges the release JVM and native inventories into a verified CycloneDX SBOM."
    dependsOn("cyclonedxDirectBom", fetchProvenanceInputs)
    inputs.file(rootProject.file("scripts/release/generate-supply-chain-evidence.py"))
    inputs.file(rootProject.file("tdlib-runtime/BUILD-MANIFEST.txt"))
    inputs.file(rootProject.file("app/gradle.lockfile"))
    inputs.file(rootProject.file("gradle/verification-metadata.xml"))
    inputs.file(rootProject.file("config/supply-chain-provenance.properties"))
    inputs.dir(rootProject.file(".tdlib-build/cache"))
    inputs.dir(rootProject.file("tdlib-runtime/generated/jniLibs"))
    inputs.dir(rootProject.file("tdlib-runtime/src/main/resources/META-INF"))
    inputs.file(layout.buildDirectory.file("reports/sbom/application-jvm.cdx.json"))
    outputs.files(
        supplyChainOutputDirectory.map { it.file("application-complete.cdx.json") },
        supplyChainOutputDirectory.map { it.file("application-complete.cdx.json.sha256") },
        supplyChainOutputDirectory.map { it.file("supply-chain-evidence.json") },
    )
    commandLine(
        "python3", rootProject.file("scripts/release/generate-supply-chain-evidence.py").absolutePath,
        "--project-root", rootProject.projectDir.absolutePath,
        "--jvm-sbom", layout.buildDirectory.file("reports/sbom/application-jvm.cdx.json").get().asFile.absolutePath,
        "--output-dir", supplyChainOutputDirectory.get().asFile.absolutePath,
        "--application-id", expectedReleaseApplicationId,
        "--version-name", expectedReleaseVersionName,
        "--version-code", expectedReleaseVersionCode.toString(),
    )
}

val validateSupplyChainSbomSchema by tasks.registering {
    group = "verification"
    description = "Validates the complete SBOM against the official CycloneDX JSON 1.6 schema."
    dependsOn(generateSupplyChainEvidence)
    doLast {
        val directory = supplyChainOutputDirectory.get().asFile
        listOf("application-complete.cdx.json", "application-complete.cdx.json.sha256", "supply-chain-evidence.json").forEach { name ->
            val artifact = directory.resolve(name)
            check(artifact.isFile && artifact.length() > 0L) { "Supply-chain evidence missing: ${artifact.absolutePath}" }
        }
        val schemaErrors = JsonParser().validate(
            directory.resolve("application-complete.cdx.json"),
            Version.VERSION_16,
        )
        check(schemaErrors.isEmpty()) {
            "Complete CycloneDX JSON 1.6 schema validation failed:\n" + schemaErrors.joinToString("\n")
        }
    }
}

val verifySupplyChainEvidence by tasks.registering {
    group = "verification"
    description = "Cross-checks complete supply-chain evidence against the final signed APK."
    dependsOn(validateSupplyChainSbomSchema, verifyPreparedReleaseMetadata)
    inputs.files(
        rootProject.file("scripts/release/verify-packaged-supply-chain.py"),
        releaseApksignerFile,
        releaseCertificateFile,
        layout.buildDirectory.file("outputs/apk/release/app-release.apk"),
        releaseMetadataFile,
        supplyChainOutputDirectory.map { it.file("application-complete.cdx.json") },
        supplyChainOutputDirectory.map { it.file("supply-chain-evidence.json") },
        rootProject.file("gradle/verification-metadata.xml"),
    )
    inputs.property("expectedReleaseCertificateSha256", expectedReleaseCertificateSha256)
    outputs.file(packagedNativeInventoryFile)
    doLast {
        val directory = supplyChainOutputDirectory.get().asFile
        val packagedVerifier = rootProject.file("scripts/release/verify-packaged-supply-chain.py")
        check(packagedVerifier.isFile) { "Packaged supply-chain verifier is missing" }
        val process = ProcessBuilder(
            "python3", packagedVerifier.absolutePath,
            "--apk-dir", layout.buildDirectory.dir("outputs/apk/release").get().asFile.absolutePath,
            "--release-metadata", releaseMetadataFile.get().asFile.absolutePath,
            "--sbom", directory.resolve("application-complete.cdx.json").absolutePath,
            "--evidence", directory.resolve("supply-chain-evidence.json").absolutePath,
            "--verification-metadata", rootProject.file("gradle/verification-metadata.xml").absolutePath,
            "--gradle-cache", file("${gradle.gradleUserHomeDir}/caches/modules-2/files-2.1").absolutePath,
            "--native-inventory-output", packagedNativeInventoryFile.get().asFile.absolutePath,
            "--release-output-dir", layout.buildDirectory.dir("outputs/release").get().asFile.absolutePath,
            "--apksigner", releaseApksignerFile.get().asFile.absolutePath,
            "--expected-certificate-sha256", expectedReleaseCertificateSha256,
            "--java-home", System.getProperty("java.home"),
        ).withSanitizedReleaseEnvironment().directory(rootProject.projectDir).inheritIO().start()
        check(process.waitFor() == 0) { "Signed APK supply-chain cross-check failed" }
    }
}

val generateReleaseBundleManifest by tasks.registering {
    group = "verification"
    description = "Atomically hashes every final Release deliverable and R8 evidence artifact."
    dependsOn(verifySupplyChainEvidence, generatePublicReleaseR8Configuration)
    val mappingDirectory = layout.buildDirectory.dir("outputs/mapping/release")
    val sbomDirectory = supplyChainOutputDirectory
    val apk = layout.buildDirectory.file("outputs/apk/release/app-release.apk")
    inputs.files(
        apk,
        releaseMetadataFile,
        sbomDirectory.map { it.file("application-complete.cdx.json") },
        sbomDirectory.map { it.file("application-complete.cdx.json.sha256") },
        sbomDirectory.map { it.file("supply-chain-evidence.json") },
        packagedNativeInventoryFile,
        mappingDirectory.map { it.file("mapping.txt") },
        mappingDirectory.map { it.file("configuration.txt") },
        mappingDirectory.map { it.file("usage.txt") },
        publicR8ConfigurationFile,
        releaseCertificateFile,
        rootProject.file("scripts/release/release-bundle-manifest.py"),
    )
    inputs.property("expectedReleaseCertificateSha256", expectedReleaseCertificateSha256)
    outputs.files(releaseBundleManifestFile, releaseBundleManifestSignatureFile)
    doLast {
        withReleasePasswordFiles { storePass, keyPass ->
            val process = ProcessBuilder(
                "python3", rootProject.file("scripts/release/release-bundle-manifest.py").absolutePath,
                "--project-root", rootProject.projectDir.absolutePath,
                "--manifest", releaseBundleManifestFile.get().asFile.absolutePath,
                "--signature", releaseBundleManifestSignatureFile.get().asFile.absolutePath,
                "--certificate-sha256", releaseCertificateFile.absolutePath,
                "--sign", "--keystore", releaseStoreFile?.absolutePath.orEmpty(), "--key-alias", releaseKeyAlias,
                "--store-pass-file", storePass.absolutePath, "--key-pass-file", keyPass.absolutePath,
                "--artifact", "apk=${apk.get().asFile.absolutePath}",
                "--artifact", "release-metadata=${releaseMetadataFile.get().asFile.absolutePath}",
                "--artifact", "complete-sbom=${sbomDirectory.get().file("application-complete.cdx.json").asFile.absolutePath}",
                "--artifact", "complete-sbom-sha256=${sbomDirectory.get().file("application-complete.cdx.json.sha256").asFile.absolutePath}",
                "--artifact", "supply-chain-evidence=${sbomDirectory.get().file("supply-chain-evidence.json").asFile.absolutePath}",
                "--artifact", "packaged-native-inventory=${packagedNativeInventoryFile.get().asFile.absolutePath}",
                "--artifact", "r8-mapping=${mappingDirectory.get().file("mapping.txt").asFile.absolutePath}",
                "--artifact", "r8-configuration=${publicR8ConfigurationFile.get().asFile.absolutePath}",
                "--artifact", "r8-usage=${mappingDirectory.get().file("usage.txt").asFile.absolutePath}",
            ).withSanitizedReleaseEnvironment().directory(rootProject.projectDir).inheritIO().start()
            check(process.waitFor() == 0) { "Release bundle manifest signing failed" }
        }
    }
}

val verifyReleaseBundleManifest by tasks.registering {
    group = "verification"
    description = "Fails if any artifact changed after the final Release bundle manifest was generated."
    dependsOn(generateReleaseBundleManifest)
    inputs.files(releaseBundleManifestFile, releaseBundleManifestSignatureFile, releaseCertificateFile,
        rootProject.file("scripts/release/release-bundle-manifest.py"))
    inputs.property("expectedReleaseCertificateSha256", expectedReleaseCertificateSha256)
    doLast {
        withReleasePasswordFiles { storePass, _ ->
            val process = ProcessBuilder(
                "python3", rootProject.file("scripts/release/release-bundle-manifest.py").absolutePath,
                "--project-root", rootProject.projectDir.absolutePath,
                "--manifest", releaseBundleManifestFile.get().asFile.absolutePath,
                "--signature", releaseBundleManifestSignatureFile.get().asFile.absolutePath,
                "--certificate-sha256", releaseCertificateFile.absolutePath, "--verify",
                "--verify-keystore-anchor", "--keystore", releaseStoreFile?.absolutePath.orEmpty(),
                "--key-alias", releaseKeyAlias, "--store-pass-file", storePass.absolutePath,
            ).withSanitizedReleaseEnvironment().directory(rootProject.projectDir).inheritIO().start()
            check(process.waitFor() == 0) { "Release bundle manifest verification failed" }
        }
    }
}

prepareLocalRelease.configure {
    setDependsOn(listOf(verifyReleaseBundleManifest))
    doLast {
        withReleasePasswordFiles { storePass, _ ->
            val process = ProcessBuilder(
                "python3", rootProject.file("scripts/release/release-bundle-manifest.py").absolutePath,
                "--project-root", rootProject.projectDir.absolutePath,
                "--manifest", releaseBundleManifestFile.get().asFile.absolutePath,
                "--signature", releaseBundleManifestSignatureFile.get().asFile.absolutePath,
                "--certificate-sha256", releaseCertificateFile.absolutePath, "--verify",
                "--verify-keystore-anchor", "--keystore", releaseStoreFile?.absolutePath.orEmpty(),
                "--key-alias", releaseKeyAlias, "--store-pass-file", storePass.absolutePath,
            ).withSanitizedReleaseEnvironment().directory(rootProject.projectDir).inheritIO().start()
            check(process.waitFor() == 0) { "Release bundle changed before prepareLocalRelease completed" }
        }
        println("prepareLocalRelease final evidence re-check passed")
    }
}

val testSupplyChainEvidenceContract by tasks.registering(Exec::class) {
    group = "verification"
    description = "Runs safe negative contract tests for release supply-chain evidence."
    dependsOn("cyclonedxDirectBom")
    commandLine("python3", rootProject.file("scripts/release/test-supply-chain-evidence.py").absolutePath)
}

val testReleaseBundleManifestContract by tasks.registering(Exec::class) {
    group = "verification"
    description = "Runs negative contracts for replaced or missing final Release evidence."
    commandLine("python3", rootProject.file("scripts/release/test-release-bundle-manifest.py").absolutePath)
}

val testReleaseVerifierContract by tasks.registering {
    group = "verification"
    description = "Runs repeatable negative contract tests against the prepared Release verifier."
    dependsOn(prepareLocalRelease)
    doLast {
        val script = rootProject.file("scripts/release/test-release-verifier.sh")
        check(script.isFile) { "Release 验证器反向测试脚本不存在" }
        val process = ProcessBuilder(
            "bash",
            script.absolutePath,
            layout.buildDirectory.dir("outputs/apk/release").get().asFile.absolutePath,
            releaseMetadataFile.get().asFile.absolutePath,
            expectedReleaseApplicationId,
            expectedReleaseVersionCode.toString(),
            expectedReleaseVersionName,
            expectedReleaseAbis,
            expectedReleaseCertificateSha256,
            expectedReleaseBuildToolsVersion,
            expectedReleaseMinSdk.toString(),
            expectedReleaseTargetSdk.toString(),
        )
            .withSanitizedReleaseEnvironment()
            .directory(rootProject.projectDir)
            .inheritIO()
            .start()
        check(process.waitFor() == 0) { "Release 验证器反向合同测试失败" }
    }
}

val verifyDebugApkAbis by tasks.registering {
    group = "verification"
    description = "Ensures the APK only advertises supported 64-bit ABIs and carries TDLib for each."
    doLast {
        val apk = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk").get().asFile
        check(apk.isFile) { "Debug APK was not produced" }
        ZipFile(apk).use { zip ->
            val nativeEntries = zip.entries().asSequence()
                .map { it.name }
                .filter { it.startsWith("lib/") && it.endsWith(".so") }
                .toList()
            val packagedAbis = nativeEntries.map { it.split('/')[1] }.toSet()
            val supportedAbis = setOf("arm64-v8a", "x86_64")
            check(packagedAbis == supportedAbis) {
                "APK ABI set must be exactly $supportedAbis, found $packagedAbis"
            }
            supportedAbis.forEach { abi ->
                check("lib/$abi/libtdjni.so" in nativeEntries) {
                    "APK is missing TDLib JNI for $abi"
                }
            }
        }
    }
}

tasks.configureEach {
    if (name == "assembleDebug") {
        finalizedBy(verifyDebugApkAbis)
    }
}
