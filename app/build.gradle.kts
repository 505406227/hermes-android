import org.gradle.api.attributes.Usage
import org.jlleitschuh.gradle.ktlint.tasks.GenerateBaselineTask
import org.jlleitschuh.gradle.ktlint.tasks.GenerateReportsTask
import java.io.File
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ktlint)
}

// ---------------------------------------------------------------------------
// Release 密钥只从构建环境读取。Debug 与预览版无需发布密钥。
// ---------------------------------------------------------------------------
val abi = providers.gradleProperty("gatewayAbi").orElse("arm64-v8a").get()
require(abi == "arm64-v8a" || abi == "x86_64")
val prepared =
    providers
        .gradleProperty("gatewayRuntime")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
val payload = rootProject.file(prepared ?: "build/hermes-$abi")
val archive = payload.resolve("runtime.tar.gz")
val runtimeFiles = layout.buildDirectory.dir("embedded/$abi")

val pythonExecutable = providers.gradleProperty("python").orElse("python")
val enableStandaloneRuntime = providers.gradleProperty("enableStandaloneRuntime").orNull == "true"

// Verify the build-host Python matches root `.python-version` only when Python-backed tasks run
// (never during `./gradlew help` or `./gradlew tasks`), while preserving ABI/runtime task caches.
val verifyBuildPython =
    tasks.register<Exec>("verifyBuildPython") {
        val guard = rootProject.file("scripts/python_version_guard.py")
        val pin = rootProject.file(".python-version")
        inputs.files(guard, pin)
        inputs.property("pythonExecutable", pythonExecutable)
        outputs.upToDateWhen { false }
        workingDir(rootProject.projectDir)
        commandLine(pythonExecutable.get(), "-I", "-B", guard.absolutePath, "--version-file", pin.absolutePath)
    }

// Development builds may reuse checked inputs. The installed app never needs a downloader.
val provisionRuntime =
    tasks.register<Exec>("provisionRuntime") {
        dependsOn(verifyBuildPython)
        onlyIf { prepared == null }
        inputs.files(
            rootProject.fileTree("gateway/runtime") {
                include("**/*.py", "**/plugin.yaml", "sources.json", "component-sources.json")
            },
        )
        inputs.property("abi", abi)
        if (prepared == null) {
            outputs.file(archive)
            outputs.dir(payload.resolve("lib"))
        }
        workingDir(rootProject.projectDir)
        commandLine(
            pythonExecutable.get(),
            "-I",
            "-B",
            "gateway/runtime/prepare.py",
            "--managed",
            "--cache",
            "build/hermes-cache",
            "--work",
            payload.path,
            "--abi",
            abi,
        )
        if (gradle.startParameter.isOffline) args("--offline")
        providers.gradleProperty("hermesRepo").orNull?.let { args("--repo", it) }
    }
val shellAssets = layout.buildDirectory.dir("phone-shell")
val phoneShell =
    tasks.register<Exec>("phoneShell") {
        dependsOn(verifyBuildPython)
        inputs.files(rootProject.fileTree("gateway/phone-shell") { include("*.py", "*.js") })
        outputs.dir(shellAssets)
        workingDir(rootProject.projectDir)
        commandLine(
            pythonExecutable.get(),
            "-I",
            "-B",
            "gateway/phone-shell/prepare.py",
            "--cache",
            "build/hermes-cache/phone-shell",
            "--output",
            shellAssets.get().asFile.absolutePath,
        )
        if (gradle.startParameter.isOffline) args("--offline")
    }
// -PgatewayRuntime bypasses provisioning. A valid archive can still carry obsolete phone tools.
val verifyPrebuiltRuntime =
    tasks.register<Exec>("verifyPrebuiltRuntime") {
        dependsOn(verifyBuildPython, provisionRuntime)
        onlyIf { prepared != null }
        val stamp =
            layout.buildDirectory
                .file("verified-gateway/$abi.txt")
                .get()
                .asFile
        inputs.file(archive)
        inputs.files(
            rootProject.fileTree("gateway/runtime") {
                include(
                    "*.py",
                    "phone_documents/*.py",
                    "phone_documents/plugin.yaml",
                    "phone_calendar/*.py",
                    "phone_calendar/plugin.yaml",
                    "phone_weekly_reminder/*.py",
                    "phone_weekly_reminder/plugin.yaml",
                )
            },
        )
        outputs.file(stamp)
        workingDir(rootProject.projectDir)
        commandLine(
            pythonExecutable.get(),
            "-I",
            "-B",
            "gateway/runtime/runtime_payload.py",
            archive.absolutePath,
            "--stamp",
            stamp.absolutePath,
        )
    }
val runtimeManifestDir = layout.buildDirectory.dir("runtime-manifest/$abi")
val generateRuntimeManifest =
    tasks.register<Exec>("generateRuntimeManifest") {
        dependsOn(verifyBuildPython, provisionRuntime, verifyPrebuiltRuntime)
        val manifestFile =
            runtimeManifestDir
                .map { it.file("runtime-manifest.sha256") }
                .get()
                .asFile
        val digestFile =
            runtimeManifestDir
                .map { it.file("runtime.sha256") }
                .get()
                .asFile
        inputs.file(archive)
        inputs.file(rootProject.file("gateway/runtime/runtime_manifest.py"))
        inputs.property("pythonExecutable", pythonExecutable)
        outputs.files(manifestFile, digestFile)
        workingDir(rootProject.projectDir)
        commandLine(
            pythonExecutable.get(),
            "-I",
            "-B",
            "gateway/runtime/runtime_manifest.py",
            archive.absolutePath,
            "--out",
            manifestFile.absolutePath,
            "--digest-out",
            digestFile.absolutePath,
        )
    }
val embedRuntime =
    tasks.register<Sync>("embedRuntime") {
        dependsOn(verifyBuildPython, verifyPrebuiltRuntime, phoneShell, generateRuntimeManifest)
        from(shellAssets) {
            include("worker.js")
            into("assets/phone-shell")
        }
        from(shellAssets) {
            include("NOTICE.txt")
            into("assets/notices")
            rename { "PhoneShell.txt" }
        }
        into(runtimeFiles)
        from(archive) {
            into("assets")
            rename { "runtime.tgz" }
        }
        from(runtimeManifestDir) {
            include("runtime-manifest.sha256", "runtime.sha256")
            into("assets")
        }
        from(payload.resolve("lib")) {
            include("libproot.so", "libloader.so", "libandroid-shmem.so", "libtalloc.so")
            into("jni/$abi")
        }
        from(rootProject.file("gateway/notices")) { into("assets/notices") }
        from(rootProject.file("LICENSE")) {
            into("assets/licenses")
            rename { "hermes-android.txt" }
        }
        doFirst {
            require(archive.isFile) { "Missing runtime.tar.gz for $abi" }
            val elf = payload.resolve("lib/libproot.so").inputStream().use { it.readNBytes(20) }
            require(elf.size == 20 && elf[18].toInt().and(255) == if (abi == "arm64-v8a") 183 else 62)
        }
    }

// Check the published prefixed AAR before packaging. This task can also warm
// an offline build without provisioning Hermes, signing or compiling the app.
val webRtcVersion = libs.versions.webrtc.get()
val webRtcAar =
    configurations
        .detachedConfiguration(libs.webrtc.get())
        .apply {
            isTransitive = false
            attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
        }.elements
        .map { it.single().asFile }
val verifyWebRtcAar =
    tasks.register("verifyWebRtcAar") {
        group = "verification"
        description = "Verify the WebRTC Android SDK archive from Maven Central"
        inputs.file(webRtcAar)
        doLast {
            val aar = webRtcAar.get()
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(aar.inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            check(actual == "9032a662101426b384b2a24c4badb2a6706cf53486591c6de00e0e2f033d21a6") {
                "Unexpected SHA-256 for ${aar.name}: $actual"
            }
        }
    }

tasks.named("preBuild") {
    dependsOn(verifyWebRtcAar)
}
tasks.matching { it.name.matches(Regex("merge.*(Assets|JniLibFolders)")) }.configureEach {
    dependsOn(embedRuntime)
}
tasks.matching { it.name.matches(Regex("(generate.*Lint.*Model|lint.*Analyze.*)")) }.configureEach {
    mustRunAfter(embedRuntime)
}

val releaseKeystoreFile: String? =
    providers
        .environmentVariable("KEYSTORE_FILE")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
val releaseKeystorePass: String? =
    providers.environmentVariable("KEYSTORE_PASS").orNull?.takeIf { it.isNotEmpty() }
val releaseKeyAlias: String =
    providers
        .environmentVariable("KEYSTORE_ALIAS")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() } ?: "hermes-android"

fun requireReleaseSigning() {
    val path =
        releaseKeystoreFile
            ?: throw GradleException(
                "签名校验失败：环境变量 KEYSTORE_FILE 未设置或为空。" +
                    "请将它设为本机签名密钥库的路径。",
            )
    val keystore = File(path)
    if (!keystore.exists()) {
        throw GradleException("签名校验失败：KEYSTORE_FILE 指向的文件不存在：$path")
    }
    if (!keystore.isFile) {
        throw GradleException("签名校验失败：KEYSTORE_FILE 不是普通文件：$path")
    }
    if (!keystore.canRead()) {
        throw GradleException("签名校验失败：KEYSTORE_FILE 不可读（检查权限）：$path")
    }
    if (releaseKeystorePass == null) {
        throw GradleException("签名校验失败：环境变量 KEYSTORE_PASS 未设置或为空")
    }
}

val validateReleaseSigning =
    tasks.register("validateReleaseSigning") {
        group = "verification"
        description = "打包前校验 KEYSTORE_FILE / KEYSTORE_PASS 是否存在且可读"
        doLast { requireReleaseSigning() }
    }

// 让显式校验先于 AGP 自带的 validateSigningRelease 与打包任务执行。
val releaseSigningTasks =
    setOf(
        "preReleaseBuild",
        "validateSigningRelease",
        "packageRelease",
        "assembleRelease",
        "bundleRelease",
    )
tasks
    .matching { it.name in releaseSigningTasks }
    .configureEach { dependsOn(validateReleaseSigning) }

android {
    namespace = "app.hermes.android"

    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"
    sourceSets.getByName("main") {
        assets.directories.add(
            runtimeFiles
                .get()
                .dir("assets")
                .asFile.path,
        )
        jniLibs.directories.add(
            runtimeFiles
                .get()
                .dir("jni")
                .asFile.path,
        )
    }
    if (enableStandaloneRuntime) {
        sourceSets.getByName("main") {
            kotlin.directories.add("src/standaloneRuntime/java")
        }
        sourceSets.getByName("test") {
            kotlin.directories.add("src/standaloneRuntimeTest/java")
        }
        sourceSets.getByName("androidTest") {
            kotlin.directories.add("src/standaloneRuntimeAndroidTest/java")
        }
    } else {
        sourceSets.getByName("main") {
            kotlin.directories.add("src/standaloneRuntimeDisabled/java")
        }
        sourceSets.getByName("test") {
            kotlin.directories.add("src/standaloneRuntimeDisabledTest/java")
        }
    }
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/*.so"
    }
    androidResources { noCompress += listOf("tgz", "ja") }

    defaultConfig {
        applicationId = "app.hermes.android"
        minSdk = 34
        targetSdk = 36
        versionCode = 54
        versionName = "1.1.2"
        ndk { abiFilters += abi }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (providers.gradleProperty("includeOverwriteUpgradeDrill").orNull != "true") {
            testInstrumentationRunnerArguments["notAnnotation"] = "app.hermes.android.TwoPhaseOverwriteUpgradeDrill"
        }
    }

    signingConfigs {
        create("release") {
            storeFile = releaseKeystoreFile?.let { file(it) }
            storePassword = releaseKeystorePass
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeystorePass
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        // A local side-by-side installation keeps the normal APK, its credentials and release signing untouched.
        if (providers.gradleProperty("enablePreview").orNull == "true") {
            create("preview") {
                applicationIdSuffix = ".preview"
                versionNameSuffix = "-preview"
                isDebuggable = false
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Android Lint 同样检查 release 变体。
    lint {
        abortOnError = true
        checkReleaseBuilds = true
        warningsAsErrors = false
        checkDependencies = true
    }
}

if (enableStandaloneRuntime) {
    androidComponents.onVariants { variant ->
        variant.sources.manifests.addStaticManifestFile("src/standaloneRuntime/AndroidManifest.xml")
    }
}

val targetVersionCode = requireNotNull(android.defaultConfig.versionCode)
val targetVersionName = requireNotNull(android.defaultConfig.versionName)
val debugUpgradeBaseVersionCode =
    providers
        .gradleProperty("debugUpgradeBaseVersionCode")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { raw ->
            require(targetVersionCode > 1) {
                "Cannot use -PdebugUpgradeBaseVersionCode when defaultConfig.versionCode=$targetVersionCode."
            }
            val parsed =
                raw.toIntOrNull()
                    ?: throw GradleException(
                        "Invalid -PdebugUpgradeBaseVersionCode='$raw': " +
                            "expected an integer in 1 until $targetVersionCode.",
                    )
            if (parsed !in 1 until targetVersionCode) {
                throw GradleException(
                    "Invalid -PdebugUpgradeBaseVersionCode=$parsed: " +
                        "expected an integer in 1 until $targetVersionCode.",
                )
            }
            parsed
        }

debugUpgradeBaseVersionCode?.let { overrideCode ->
    androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
        variant.outputs.forEach { output ->
            output.versionCode.set(overrideCode)
            output.versionName.set("$targetVersionName-base$overrideCode-debug")
        }
    }
}

// Check every source set. A changed file loses its entire previous baseline.
val observedKtlint = layout.buildDirectory.file("ktlint/observed.xml")
val reviewedKtlint = layout.buildDirectory.file("ktlint/reviewed.xml")
ktlint {
    android = true
    ignoreFailures = false
    baseline = reviewedKtlint.get().asFile
}

val observedBaseline =
    tasks.named<GenerateBaselineTask>("ktlintGenerateBaseline") {
        mustRunAfter(verifyBuildPython)
        baselineFile.set(observedKtlint)
    }

val reviewKtlintBaseline =
    tasks.register<Exec>("reviewKtlintBaseline") {
        dependsOn(verifyBuildPython, observedBaseline)
        val verifier = rootProject.file("scripts/ktlint_baseline.py")
        inputs.files(verifier, file("ktlint-baseline.sha256"), observedKtlint)
        inputs.files(fileTree("src") { include("**/*.kt") })
        outputs.file(reviewedKtlint)
        commandLine(pythonExecutable.get(), "-I", "-B", verifier)
    }

tasks.withType<GenerateReportsTask>().configureEach {
    if (name.endsWith("Check")) dependsOn(reviewKtlintBaseline)
}

val kotlinPsiAuditClasspath =
    configurations.create("kotlinPsiAuditClasspath") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }

tasks.register("writeKotlinPsiAuditClasspath") {
    val files = objects.fileCollection().from(kotlinPsiAuditClasspath)
    val outputFile = layout.buildDirectory.file("audit/kotlin-psi-classpath.txt")
    inputs.files(files)
    outputs.file(outputFile)
    doLast {
        val target = outputFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(files.files.joinToString(File.pathSeparator) { it.absolutePath })
    }
}

dependencies {
    kotlinPsiAuditClasspath("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
    implementation(project(":runtime-engine")) {
        // Android ships org.json on the bootclasspath; unit tests pull real org.json via testImplementation.
        exclude(group = "org.json", module = "json")
    }
    if (enableStandaloneRuntime) {
        implementation(project(":runtime-contract")) {
            // Android ships org.json on the bootclasspath; unit tests pull real org.json via testImplementation.
            exclude(group = "org.json", module = "json")
        }
    }
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.reorderable)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.health.connect.client)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.okhttp)
    implementation(libs.webrtc) { version { strictly(webRtcVersion) } }
    implementation(if (abi == "arm64-v8a") libs.geckoview.arm64 else libs.geckoview.x8664)
    implementation(libs.commonmark)
    implementation(libs.commonmark.tables)
    implementation(libs.commonmark.strikethrough)
    implementation(libs.commonmark.task.list)
    implementation(libs.androidsvg)
    implementation(libs.mlkit.text.recognition.chinese)
    // Configured programmatically only after the owner opts in to a specific relay project.
    implementation(libs.firebase.messaging)
    implementation(libs.play.services.tasks)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.okhttp.tls)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    // 单元测试必须用真实 org.json：android.jar 里的 org.json 是桩，
    // testOptions.unitTests.isReturnDefaultValues=true 会让它静默返回默认值，
    // 导致所有 JSON 解析断言变成假绿。此依赖仅在 test 运行时生效，不影响 APK。
    testImplementation(libs.json)
}
