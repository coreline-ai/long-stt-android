import java.security.MessageDigest
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Properties
import java.util.jar.JarFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val assetManifestProvider = providers.gradleProperty("assetManifest")
    .map { rootProject.file(it) }
    .orElse(rootProject.file("config/asset-manifest.tsv"))
val fontNotice = rootProject.file("config/font-notice.md")

/**
 * Release secrets are intentionally read only from local Gradle properties or the process
 * environment. They must never be added to this repository, build output, or diagnostics.
 */
fun releaseSigningValue(gradleProperty: String, environmentVariable: String): String? =
    providers.gradleProperty(gradleProperty)
        .orElse(providers.environmentVariable(environmentVariable))
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

val releaseStoreFile = releaseSigningValue("longSttReleaseStoreFile", "LONG_STT_RELEASE_STORE_FILE")
val releaseStorePassword = releaseSigningValue("longSttReleaseStorePassword", "LONG_STT_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("longSttReleaseKeyAlias", "LONG_STT_RELEASE_KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("longSttReleaseKeyPassword", "LONG_STT_RELEASE_KEY_PASSWORD")
val releaseCertificateSha256 = releaseSigningValue(
    "longSttReleaseCertificateSha256",
    "LONG_STT_RELEASE_CERT_SHA256",
)?.replace(":", "")?.lowercase()
val productionSigningConfigured = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
    releaseCertificateSha256,
).all { it != null }

fun commandOutput(vararg command: String): String {
    val standardOutput = ByteArrayOutputStream()
    val errorOutput = ByteArrayOutputStream()
    val result = project.exec {
        commandLine(*command)
        isIgnoreExitValue = true
        this.standardOutput = standardOutput
        this.errorOutput = errorOutput
    }
    check(result.exitValue == 0) {
        "Required source verification command failed: ${command.firstOrNull().orEmpty()}"
    }
    return standardOutput.toString(Charsets.UTF_8.name()).trim()
}

fun normalizedGitRemote(value: String): String = value.trim().removeSuffix("/").removeSuffix(".git")

fun signedJarLeafCertificateFingerprints(bundle: File): Set<String> {
    val fingerprints = linkedSetOf<String>()
    val buffer = ByteArray(8 * 1024)
    JarFile(bundle, true).use { jar ->
        val entries = jar.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory || entry.name.startsWith("META-INF/", ignoreCase = true)) continue
            jar.getInputStream(entry).use { input ->
                while (input.read(buffer) >= 0) Unit
            }
            val entrySigners = entry.codeSigners.orEmpty()
            check(entrySigners.isNotEmpty()) { "Release AAB contains unsigned content." }
            entrySigners.forEach { signer ->
                val leaf = signer.signerCertPath.certificates.firstOrNull() ?: return@forEach
                fingerprints += MessageDigest.getInstance("SHA-256")
                    .digest(leaf.encoded)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            }
        }
    }
    return fingerprints
}

val verifyAssetProvenance = tasks.register("verifyAssetProvenance") {
    group = "verification"
    description = "Verifies packaged visual asset paths, sizes, SHA-256 values, and font notice."
    inputs.file(assetManifestProvider)
    inputs.file(fontNotice)
    inputs.files(
        fileTree("src/main/res") {
            include("drawable*/**", "mipmap*/**", "font/**")
            exclude("**/.gitkeep")
        },
    )

    doLast {
        val manifest = assetManifestProvider.get()
        check(manifest.isFile) { "Asset manifest is missing: ${manifest.absolutePath}" }
        check(fontNotice.isFile) { "Font notice is missing: ${fontNotice.absolutePath}" }
        val fontNoticeText = fontNotice.readText()
        check(fontNoticeText.contains("does not package")) {
            "Font notice must state the bundled-font policy"
        }

        data class AssetRecord(val path: String, val bytes: Long, val sha256: String, val source: String)
        val records = manifest.readLines()
            .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            .mapIndexed { index, line ->
                val columns = line.split('\t')
                check(columns.size == 4) { "${manifest.name}:${index + 1} must contain 4 tab-separated columns" }
                val bytes = columns[1].toLongOrNull()
                    ?: error("${manifest.name}:${index + 1} has an invalid byte count")
                AssetRecord(columns[0], bytes, columns[2], columns[3])
            }
        check(records.isNotEmpty()) { "Asset manifest must not be empty" }
        check(records.map(AssetRecord::path).distinct().size == records.size) { "Asset manifest contains duplicate paths" }

        val manifestPaths = records.map(AssetRecord::path).toSet()
        val packagedAssets = fileTree("src/main/res") {
            include("drawable*/**", "mipmap*/**", "font/**")
            exclude("**/.gitkeep")
        }.files.map { it.relativeTo(rootProject.projectDir).invariantSeparatorsPath }.toSet()
        check(manifestPaths == packagedAssets) {
            val missing = packagedAssets - manifestPaths
            val unexpected = manifestPaths - packagedAssets
            "Asset manifest mismatch. missing=$missing unexpected=$unexpected"
        }

        records.forEach { record ->
            val file = rootProject.file(record.path)
            check(file.isFile) { "Manifest asset is missing: ${record.path}" }
            check(record.bytes == file.length()) {
                "Asset size mismatch for ${record.path}: expected=${record.bytes}, actual=${file.length()}"
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            check(record.sha256.matches(Regex("[0-9a-f]{64}"))) {
                "Invalid SHA-256 in manifest for ${record.path}"
            }
            check(record.sha256 == hash) { "Asset SHA-256 mismatch for ${record.path}" }
            check(record.source.isNotBlank()) { "Asset source/license note is required for ${record.path}" }
        }

        val bundledFonts = fileTree("src/main/res/font") { include("**/*") }.files
        check(bundledFonts.isEmpty() || fontNoticeText.contains("future bundled font")) {
            "Bundled fonts require an explicit redistribution notice"
        }
    }
}

val verifyReleaseSurface = tasks.register("verifyReleaseSurface") {
    group = "verification"
    description = "Verifies that the Release manifest and source keep Debug automation and sensitive diagnostics out."
    dependsOn("processReleaseMainManifest")
    inputs.file("src/main/AndroidManifest.xml")
    inputs.files(fileTree("src/main/java") { include("**/*.kt") })
    inputs.file("src/main/cpp/jni.c")

    doLast {
        val mergedManifest = fileTree(layout.buildDirectory) {
            include("intermediates/**/release/**/AndroidManifest.xml")
        }.files.firstOrNull { file ->
            file.invariantSeparatorsPath.contains("merged_manifest") ||
                file.invariantSeparatorsPath.contains("merged_manifests")
        } ?: error("Release merged manifest was not produced")
        val manifestText = mergedManifest.readText()
        check("android.permission.RECORD_AUDIO" in manifestText) { "Release is missing microphone permission" }
        check("android.permission.FOREGROUND_SERVICE_MICROPHONE" in manifestText) {
            "Release is missing microphone foreground-service permission"
        }
        check("android:required=\"false\"" in manifestText) { "Microphone feature must stay optional" }
        check("android:foregroundServiceType=\"microphone\"" in manifestText) {
            "Recorder foreground-service type is missing"
        }
        check("android:foregroundServiceType=\"dataSync\"" in manifestText) {
            "Transcription foreground-service type is missing"
        }
        check(
                "SummaryProbeActivity" !in manifestText &&
                "DebugSttAuditActivity" !in manifestText &&
                "DebugRecordingAuditActivity" !in manifestText &&
                "DebugLongSingleFileAuditActivity" !in manifestText &&
                "DebugTranscriptChatAuditActivity" !in manifestText &&
                "com.google.android.aicore" !in manifestText,
        ) {
            "Release manifest must not expose Debug-only audit/probe activities"
        }
        // AndroidX profileinstaller legitimately contributes its own receiver. The app's adb
        // automation is identified by this action and must never appear in Release.
        check("com.stt.benchmark.RUN_STT" !in manifestText && "DebugTranscription" !in manifestText) {
            "Release manifest must not declare an automation receiver"
        }

        val directLogs = fileTree("src/main/java") { include("**/*.kt") }.files.filter { file ->
            !file.invariantSeparatorsPath.endsWith("core/AppLog.kt") &&
                ("import android.util.Log" in file.readText() || Regex("\\bLog\\.").containsMatchIn(file.readText()))
        }
        check(directLogs.isEmpty()) {
            "Application logs must use the Debug-only AppLog boundary: ${directLogs.joinToString { it.name }}"
        }
        val mainActivity = file("src/main/java/com/stt/benchmark/MainActivity.kt").readText()
        check("if (BuildConfig.DEBUG)" in mainActivity) { "Automation receiver must remain Debug-gated" }
        check("enabled = BuildConfig.DEBUG" in mainActivity) { "Automation intents must remain Debug-gated" }
        val nativeBridge = file("src/main/cpp/jni.c").readText()
        check(
            "#ifdef NDEBUG" in nativeBridge &&
                "whisper_log_set(long_stt_discard_log" in nativeBridge &&
                Regex("configure_whisper_logging\\(\\);\\s*context = whisper_init_with_params").containsMatchIn(nativeBridge) &&
                Regex("configure_whisper_logging\\(\\);\\s*return whisper_init_with_params").containsMatchIn(nativeBridge) &&
                Regex("configure_whisper_logging\\(\\);\\s*context = whisper_init_from_file_with_params").containsMatchIn(nativeBridge),
        ) {
            "Release native logging must discard whisper.cpp diagnostics and internal model paths"
        }
    }
}

val verify16KbAlignment = tasks.register("verify16KbAlignment") {
    group = "verification"
    description = "Checks Debug/Release APK ZIP and arm64 ELF LOAD alignment for 16KB page-size compatibility."
    dependsOn("packageDebug", "packageRelease")
    inputs.files(
        file("build/outputs/apk/debug/app-debug.apk"),
        file("build/outputs/apk/release/app-release.apk"),
        file("build/outputs/apk/release/app-release-unsigned.apk"),
        // Limit task inputs to the two variants that this gate actually reads. A broad
        // merged_native_libs input also captures deviceTest output and makes Gradle require an
        // unrelated mergeDeviceTestNativeLibs dependency whenever all artifacts are built.
        fileTree("build/intermediates/merged_native_libs/debug") { include("**/arm64-v8a/*.so") },
        fileTree("build/intermediates/merged_native_libs/release") { include("**/arm64-v8a/*.so") },
    )

    doLast {
        val sdkPath = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
            ?: error("ANDROID_HOME or ANDROID_SDK_ROOT is required for verify16KbAlignment")
        val sdk = file(sdkPath)
        val zipalign = File(sdk, "build-tools").listFiles()
            ?.sortedBy { it.name }
            ?.lastOrNull { File(it, "zipalign").canExecute() }
            ?.let { File(it, "zipalign") }
            ?: error("Android build-tools zipalign is missing under ${sdk.absolutePath}")
        val readelf = File(sdk, "ndk/28.2.13676358").walkTopDown()
            .firstOrNull { it.name == "llvm-readelf" && it.canExecute() }
            ?: error("NDK llvm-readelf is missing")

        fun runTool(vararg command: String): String {
            val output = ByteArrayOutputStream()
            project.exec {
                commandLine(*command)
                standardOutput = output
                errorOutput = output
            }
            return output.toString(Charsets.UTF_8)
        }

        val releaseApk = listOf(
            file("build/outputs/apk/release/app-release.apk"),
            file("build/outputs/apk/release/app-release-unsigned.apk"),
        ).firstOrNull { it.isFile }
            ?: error("Release APK is missing. Build packageRelease before verify16KbAlignment.")
        listOf(file("build/outputs/apk/debug/app-debug.apk"), releaseApk).forEach { apk ->
            check(apk.isFile) { "APK is missing: ${apk.absolutePath}" }
            runTool(zipalign.absolutePath, "-c", "-P", "16", "-v", "4", apk.absolutePath)
        }

        listOf("debug", "release").forEach { variant ->
            val libraries = fileTree("build/intermediates/merged_native_libs/$variant") {
                include("**/arm64-v8a/*.so")
            }.files
            check(libraries.isNotEmpty()) { "No arm64 libraries found for $variant" }
            libraries.forEach { library ->
                val headers = runTool(readelf.absolutePath, "-l", library.absolutePath)
                val loadAlignments = Regex("""LOAD.*(?:0x([0-9a-fA-F]+)|2\\*\\*(\\d+))""")
                    .findAll(headers)
                    .map { match ->
                        match.groups[1]?.value?.toLong(16)
                            ?: (1L shl match.groups[2]!!.value.toInt())
                    }
                    .toList()
                check(loadAlignments.isNotEmpty()) { "No ELF LOAD headers found: ${library.name}" }
                check(loadAlignments.all { it >= 16L * 1024L }) {
                    "ELF LOAD alignment below 16KB for ${library.name}: $loadAlignments"
                }
            }
        }
    }
}

// Every Android variant runs provenance verification before resource processing/build output.
tasks.configureEach {
    if (name == "preBuild" || (name.startsWith("pre") && name.endsWith("Build"))) {
        dependsOn(verifyAssetProvenance)
    }
    if (name == "assembleRelease") {
        finalizedBy(verifyReleaseSurface)
    }
}

android {
    namespace = "com.stt.benchmark"
    compileSdk = 36
    // NDK r28+: ELF LOAD 세그먼트 16KB 정렬 기본값
    // (r27 이하는 CMakeLists 의 -Wl,-z,max-page-size=16384 로 보완)
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.stt.benchmark"
        minSdk = 26
        targetSdk = 36
        // largeHeap 는 AndroidManifest.xml (android:largeHeap="true") 에서 설정
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Preserve any previously installed test-only package even when its signing key differs.
        testApplicationId = "com.stt.benchmark.p1test"

        // whisper.cpp용 ABI 필터 (ARM64 우선)
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags("-std=c++17")
                arguments("-DANDROID_STL=c++_shared")
                // Debug 빌드에서도 Release 최적화 강제 (whisper 성능 필수)
                arguments("-DCMAKE_BUILD_TYPE=Release")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (productionSigningConfigured) {
            create("productionRelease") {
                storeFile = file(requireNotNull(releaseStoreFile))
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (productionSigningConfigured) {
                signingConfig = signingConfigs.getByName("productionRelease")
            }
        }
        debug {
            isDebuggable = true
        }
        // Connected tests must never clear the primary com.stt.benchmark package or its long-STT data.
        create("deviceTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".deviceTest"
            versionNameSuffix = "-device-test"
            matchingFallbacks += listOf("debug")
        }
    }

    testBuildType = "deviceTest"

    // deviceTest is a data-safe clone of debug. Build type inheritance does not
    // inherit source-set files, so reuse the opt-in AICore probe activity/manifest.
    sourceSets.getByName("deviceTest") {
        java.srcDir("src/debug/java")
        manifest.srcFile("src/debug/AndroidManifest.xml")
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
        viewBinding = true
        buildConfig = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.8"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // 16KB page size:
        // - useLegacyPackaging=false → .so 를 APK 에 비압축(Stored) 저장
        // - AGP 8.5.1+ 가 비압축 .so 를 16KB zip boundary 로 정렬
        // - AGP < 8.5.1 에서는 zip 정렬 실패 → Play / 16KB 기기 설치 문제
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

val releaseBundle = layout.buildDirectory.file("outputs/bundle/release/app-release.aab")
val releaseProvenance = layout.buildDirectory.file("outputs/security/release-provenance.json")
val whisperVerificationReport = layout.buildDirectory.file("outputs/security/whisper-source.properties")
val whisperLockFile = rootProject.file("third_party/whisper.cpp.lock")
val pinnedWhisperSource = rootProject.file("third_party/whisper.cpp").canonicalFile

val verifyWhisperSource = tasks.register("verifyWhisperSource") {
    group = "verification"
    description = "Verifies the actual pinned whisper.cpp checkout, not only the lock-file label."
    inputs.file(whisperLockFile)
    outputs.file(whisperVerificationReport)
    outputs.upToDateWhen { false }

    doLast {
        check(whisperLockFile.isFile) { "Pinned whisper.cpp lock is missing." }
        check(File(pinnedWhisperSource, ".git").isDirectory) {
            "Pinned whisper.cpp checkout is missing. Run scripts/setup_whisper.sh."
        }
        check(System.getenv("WHISPER_CPP_DIR").isNullOrBlank()) {
            "Release verification does not allow an external WHISPER_CPP_DIR."
        }

        val lock = whisperLockFile.readLines()
            .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            .associate { line ->
                val separator = line.indexOf('=')
                check(separator > 0) { "Invalid whisper.cpp lock entry." }
                line.substring(0, separator) to line.substring(separator + 1)
            }
        val expectedRemote = lock["WHISPER_CPP_REMOTE"].orEmpty()
        val expectedCommit = lock["WHISPER_CPP_COMMIT"].orEmpty()
        val expectedVersion = lock["WHISPER_CPP_VERSION"].orEmpty()
        check(expectedCommit.matches(Regex("[0-9a-f]{40}"))) { "Invalid pinned whisper.cpp commit." }
        check(expectedVersion.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+"))) {
            "Invalid pinned whisper.cpp version."
        }

        val actualCommit = commandOutput(
            "git", "-C", pinnedWhisperSource.absolutePath, "rev-parse", "HEAD",
        )
        val actualTree = commandOutput(
            "git", "-C", pinnedWhisperSource.absolutePath, "rev-parse", "HEAD^{tree}",
        )
        val actualRemote = commandOutput(
            "git", "-C", pinnedWhisperSource.absolutePath, "config", "--get", "remote.origin.url",
        )
        val workingTreeChanges = commandOutput(
            "git", "-C", pinnedWhisperSource.absolutePath,
            "status", "--porcelain", "--untracked-files=all",
        )
        val upstreamCmake = File(pinnedWhisperSource, "CMakeLists.txt")
        check(upstreamCmake.isFile) { "Pinned whisper.cpp CMakeLists.txt is missing." }
        val actualVersion = Regex("project\\(\"whisper\\.cpp\" VERSION ([0-9]+\\.[0-9]+\\.[0-9]+)\\)")
            .find(upstreamCmake.readText())
            ?.groupValues
            ?.get(1)
            .orEmpty()

        check(actualCommit == expectedCommit) { "Pinned whisper.cpp commit does not match the lock." }
        check(actualTree.matches(Regex("[0-9a-f]{40}"))) { "Pinned whisper.cpp tree is invalid." }
        check(normalizedGitRemote(actualRemote) == normalizedGitRemote(expectedRemote)) {
            "Pinned whisper.cpp remote does not match the lock."
        }
        check(workingTreeChanges.isBlank()) { "Pinned whisper.cpp checkout has local changes." }
        check(actualVersion == expectedVersion) { "Pinned whisper.cpp version does not match the lock." }

        val report = whisperVerificationReport.get().asFile
        report.parentFile.mkdirs()
        report.writeText(
            "commit=$actualCommit\n" +
                "tree=$actualTree\n" +
                "version=$actualVersion\n",
        )
    }
}

val releaseQualityGate = tasks.register("releaseQualityGate") {
    group = "verification"
    description =
        "Runs app/OAuth tests, lint, builds, release-surface, asset, and 16KB checks without external accounts, devices, or signing secrets."
    dependsOn(
        verifyWhisperSource,
        verifyAssetProvenance,
        "testDebugUnitTest",
        ":codex-oauth-android:testDebugUnitTest",
        "lintDebug",
        "lintRelease",
        "assembleDebug",
        "assembleRelease",
        verifyReleaseSurface,
        verify16KbAlignment,
    )
}

val prepareProductionRelease = tasks.register("prepareProductionRelease") {
    group = "release"
    description = "Removes only stale production AAB and provenance outputs before verification."
    outputs.upToDateWhen { false }

    doLast {
        listOf(releaseBundle.get().asFile, releaseProvenance.get().asFile).forEach { output ->
            if (output.exists()) {
                check(output.delete()) { "Unable to remove stale production output: ${output.name}" }
            }
        }
    }
}

val verifyProductionSigning = tasks.register("verifyProductionSigning") {
    group = "verification"
    description = "Fails closed unless every external production-signing input is configured."
    dependsOn(prepareProductionRelease)

    doLast {
        check(productionSigningConfigured) {
            "Production signing configuration is incomplete. See docs/PRODUCTION_SIGNING.md."
        }
        check(file(requireNotNull(releaseStoreFile)).isFile) {
            "Production signing keystore is unavailable. See docs/PRODUCTION_SIGNING.md."
        }
        check(android.buildTypes.getByName("release").signingConfig?.name == "productionRelease") {
            "Release variant is not connected to the production signing configuration."
        }
        check(requireNotNull(releaseCertificateSha256).matches(Regex("[0-9a-f]{64}"))) {
            "Production certificate SHA-256 is invalid. See docs/PRODUCTION_SIGNING.md."
        }
    }
}

val productionEntryPointRequested = gradle.startParameter.taskNames.any { requestedTask ->
    requestedTask.substringAfterLast(':') in setOf("productionReleaseBundle", "writeReleaseProvenance")
}
val productionBundleNeedsGate = productionEntryPointRequested || productionSigningConfigured

if (productionBundleNeedsGate) {
    releaseQualityGate.configure {
        dependsOn(prepareProductionRelease)
        mustRunAfter(verifyProductionSigning)
    }
}

// Keep unsigned `bundleRelease` available for development. A production request or any build
// with complete signing inputs hard-depends at the actual AAB packaging boundary so a failed
// quality/signing gate cannot still create a bundle, including under `--continue`.
tasks.configureEach {
    if (name == "packageReleaseBundle" && productionBundleNeedsGate) {
        dependsOn(releaseQualityGate, verifyProductionSigning)
    }
    if (name == "bundleRelease") {
        mustRunAfter(releaseQualityGate, verifyProductionSigning)
    }
}

gradle.taskGraph.whenReady {
    val taskPaths = allTasks.mapTo(linkedSetOf()) { it.path }
    val hasProductionEntry =
        ":app:productionReleaseBundle" in taskPaths || ":app:writeReleaseProvenance" in taskPaths
    val hasSignedPackage = productionSigningConfigured && ":app:packageReleaseBundle" in taskPaths
    if (hasProductionEntry || hasSignedPackage) {
        check(gradle.startParameter.excludedTaskNames.isEmpty()) {
            "Production release does not allow Gradle task exclusions (-x)."
        }
        check(hasProductionEntry) {
            "Signed release bundles must use :app:productionReleaseBundle."
        }
        val requiredTasks = setOf(
            ":app:verifyWhisperSource",
            ":app:releaseQualityGate",
            ":app:verifyProductionSigning",
            ":app:writeReleaseProvenance",
        )
        check(requiredTasks.all(taskPaths::contains)) {
            "Production release task graph is missing a required security gate."
        }
    }
}

val writeReleaseProvenance = tasks.register("writeReleaseProvenance") {
    group = "release"
    description = "Verifies the signed production AAB and writes its non-secret SHA-256 provenance."
    dependsOn(releaseQualityGate, verifyProductionSigning, "bundleRelease")
    inputs.file(releaseBundle)
    inputs.file(whisperVerificationReport)
    outputs.file(releaseProvenance)

    doLast {
        val bundle = releaseBundle.get().asFile
        check(bundle.isFile) { "Signed release bundle is missing." }
        val jarSigner = File(System.getProperty("java.home"), "bin/jarsigner")
        check(jarSigner.canExecute()) { "JDK jarsigner is required to verify the release bundle." }
        val verification = providers.exec {
            commandLine(jarSigner.absolutePath, "-verify", "-certs", bundle.absolutePath)
        }.result.get()
        check(verification.exitValue == 0) { "Release AAB signature verification failed." }
        val signerFingerprints = signedJarLeafCertificateFingerprints(bundle)
        val expectedSigner = requireNotNull(releaseCertificateSha256)
        check(signerFingerprints == setOf(expectedSigner)) {
            "Release AAB signer certificate does not match the approved certificate."
        }

        val digest = MessageDigest.getInstance("SHA-256")
        bundle.inputStream().buffered().use { input ->
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val provenance = releaseProvenance.get().asFile
        provenance.parentFile.mkdirs()
        val sourceRevision = System.getenv("GITHUB_SHA")?.takeIf { it.isNotBlank() } ?: "local"
        val whisperSource = Properties().apply {
            whisperVerificationReport.get().asFile.inputStream().use { input -> load(input) }
        }
        val whisperCommit = whisperSource.getProperty("commit").orEmpty()
        val whisperTree = whisperSource.getProperty("tree").orEmpty()
        val whisperVersion = whisperSource.getProperty("version").orEmpty()
        check(whisperCommit.matches(Regex("[0-9a-f]{40}"))) { "Verified whisper.cpp commit is unavailable." }
        check(whisperTree.matches(Regex("[0-9a-f]{40}"))) { "Verified whisper.cpp tree is unavailable." }
        provenance.writeText(
            """
            {
              "artifact": "${bundle.name}",
              "sha256": "$sha256",
              "versionCode": ${android.defaultConfig.versionCode},
              "versionName": "${android.defaultConfig.versionName}",
              "sourceRevision": "$sourceRevision",
              "whisperCommit": "$whisperCommit",
              "whisperTree": "$whisperTree",
              "whisperVersion": "$whisperVersion",
              "signerCertificateSha256": "$expectedSigner",
              "createdAtUtc": "${Instant.now()}",
              "signatureVerified": true
            }
            """.trimIndent() + "\n",
        )
    }
}

tasks.register("productionReleaseBundle") {
    group = "release"
    description = "Quality-gates, builds, signature-verifies, and records provenance for the production AAB."
    dependsOn(writeReleaseProvenance)
}

dependencies {
    // Source-parity Codex OAuth library. App integration remains isolated under summary/.
    implementation(project(":codex-oauth-android"))

    // AndroidX Core
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("com.google.android.gms:play-services-auth:21.6.0")

    // Jetpack Compose
    implementation(platform("androidx.compose:compose-bom:2024.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.7.3")

    // 테스트
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation(platform("androidx.compose:compose-bom:2024.02.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test:core-ktx:1.5.0")
    testImplementation("org.robolectric:robolectric:4.12.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.02.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")

    // Galaxy S25 AICore 빠른 요약 사전 검증용. 정식 기능 전까지 테스트 APK에만 포함한다.
    androidTestImplementation("com.google.mlkit:genai-summarization:1.0.0-beta1")
}
