plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ktlint)
}

val rawHostCertPins =
    providers
        .gradleProperty("standaloneRuntimeHostCertSha256")
        .orNull
        ?.trim()
        .orEmpty()
require(rawHostCertPins.none { it == '\n' || it == '\r' }) {
    "standaloneRuntimeHostCertSha256 must be a single line"
}
val escapedHostCertPins = rawHostCertPins.replace("\\", "\\\\").replace("\"", "\\\"")
val enableSyntheticGatewayFixture =
    providers.gradleProperty("enableStandaloneRuntimeSyntheticFixture").orNull == "true"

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
val appRuntimeManifestDir = project(":app").layout.buildDirectory.dir("runtime-manifest/$abi")
val standaloneRuntimeFiles = layout.buildDirectory.dir("embedded/$abi")

val embedStandaloneRuntime =
    if (!enableSyntheticGatewayFixture) {
        tasks.register<Sync>("embedStandaloneRuntime") {
            dependsOn(":app:generateRuntimeManifest")
            into(standaloneRuntimeFiles)
            from(archive) {
                into("assets")
                rename { "runtime.tgz" }
            }
            from(appRuntimeManifestDir) {
                include("runtime-manifest.sha256", "runtime.sha256")
                into("assets")
            }
            from(payload.resolve("lib")) {
                include("libproot.so", "libloader.so", "libandroid-shmem.so", "libtalloc.so")
                into("jni/$abi")
            }
            from(rootProject.file("gateway/notices")) {
                exclude(
                    "PhoneShell.txt",
                    "PhoneShellModules.txt",
                    "WebRTC.txt",
                    "WebRTC-Android.txt",
                    "WebRTC-Dependencies.txt",
                )
                into("assets/notices")
            }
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
    } else {
        null
    }

embedStandaloneRuntime?.let { task ->
    tasks.matching { it.name.matches(Regex("merge.*(Assets|JniLibFolders)")) }.configureEach {
        dependsOn(task)
    }
    tasks.matching { it.name.matches(Regex("(generate.*Lint.*Model|lint.*Analyze.*)")) }.configureEach {
        mustRunAfter(task)
    }
}

android {
    namespace = "app.hermes.android.runtime"

    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "app.hermes.android.runtime"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-slice1"
        ndk { abiFilters += abi }
        buildConfigField("String", "PINNED_HOST_CERT_SHA256", "\"$escapedHostCertPins\"")
    }

    if (!enableSyntheticGatewayFixture) {
        sourceSets.getByName("main") {
            assets.directories.add(
                standaloneRuntimeFiles
                    .get()
                    .dir("assets")
                    .asFile.path,
            )
            jniLibs.directories.add(
                standaloneRuntimeFiles
                    .get()
                    .dir("jni")
                    .asFile.path,
            )
        }
    }

    sourceSets.getByName("debug") {
        kotlin.directories.add(
            if (enableSyntheticGatewayFixture) {
                "src/syntheticFixture/kotlin"
            } else {
                "src/debugReal/kotlin"
            },
        )
    }

    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/*.so"
    }
    androidResources { noCompress += listOf("tgz") }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

ktlint {
    android = true
    ignoreFailures = false
}

dependencies {
    implementation(project(":runtime-contract")) {
        // Android provides org.json on the bootclasspath.
        exclude(group = "org.json", module = "json")
    }
    implementation(project(":runtime-engine")) {
        // Android provides org.json on the bootclasspath.
        exclude(group = "org.json", module = "json")
    }
}
