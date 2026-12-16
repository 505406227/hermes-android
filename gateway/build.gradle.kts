import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
}

val payload = rootProject.file(providers.gradleProperty("gatewayRuntime").get())
val abi = providers.gradleProperty("gatewayAbi").orElse("arm64-v8a").get()
require(abi == "arm64-v8a" || abi == "x86_64")
val archive = payload.resolve("runtime.tar.gz")
val fingerprint = MessageDigest.getInstance("SHA-256").let { digest ->
    archive.inputStream().buffered().use { input ->
        val buf = ByteArray(128 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}
val generated = layout.buildDirectory.dir("prepared")
val prepareGateway = tasks.register<Sync>("prepareGateway") {
    into(generated)
    // Android's asset merger silently expands *.gz and removes the suffix.
    from(archive) {
        into("assets")
        rename { "runtime.tgz" }
    }
    from(payload.resolve("lib")) {
        include("libproot.so", "libloader.so", "libandroid-shmem.so", "libtalloc.so")
        into("jni/$abi")
    }
    from("notices") { into("assets/notices") }
    from(rootProject.file("app/src/main/assets/licenses")) {
        include("apache-2.0.txt", "public-suffix-list-mpl-2.0.txt")
        into("assets/notices")
    }
    doFirst {
        val elf = payload.resolve("lib/libproot.so").inputStream().use { it.readNBytes(20) }
        require(elf.size == 20 && elf[18].toInt().and(255) == if (abi == "arm64-v8a") 183 else 62)
    }
}

android {
    namespace = "app.hermes.android.gateway"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "app.hermes.android.gateway"
        minSdk = 29
        targetSdk = 34
        versionCode = 33
        versionName = "1.0.4-local.1"
        buildConfigField("String", "ARCHIVE_ID", "\"guest-$fingerprint\"")
        manifestPlaceholders["clientId"] = "app.hermes.android.local"
    }
    signingConfigs {
        create("release") {
            storeFile = providers.environmentVariable("KEYSTORE_FILE").orNull?.let { file(it) }
            storePassword = providers.environmentVariable("KEYSTORE_PASS").orNull
            keyAlias = providers.environmentVariable("KEYSTORE_ALIAS").orNull ?: "hermes-android"
            keyPassword = storePassword
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["clientId"] = "app.hermes.android.local.debug"
        }
        release {
            signingConfig = signingConfigs.getByName("release")
        }
    }
    buildFeatures { buildConfig = true }
    sourceSets.getByName("main") {
        kotlin.directories.add(rootProject.file("device/src/main/java").path)
        assets.directories.add(generated.get().dir("assets").asFile.path)
        jniLibs.directories.add(generated.get().dir("jni").asFile.path)
    }
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/*.so"
    }
    androidResources { noCompress += "tgz" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { abortOnError = true }
}

tasks.named("preBuild") { dependsOn(prepareGateway) }

dependencies {
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.json)
}
