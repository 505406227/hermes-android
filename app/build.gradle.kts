plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ktlint)
}

// ---------------------------------------------------------------------------
// Release 密钥只从构建环境读取。Debug 与预览版无需发布密钥。
// ---------------------------------------------------------------------------
val localPreview = providers.gradleProperty("devicePreview").orNull == "true"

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
    sourceSets.getByName("main").kotlin.directories.add(rootProject.file("device/src/main/java").path)

    defaultConfig {
        applicationId = if (localPreview) "app.hermes.android.local" else "app.hermes.android"
        minSdk = 26
        targetSdk = 34
        versionCode = if (localPreview) 33 else 32
        versionName = if (localPreview) "1.0.4-local.1" else "1.0.4"
        buildConfigField("boolean", "DEVICE_PREVIEW", localPreview.toString())
        manifestPlaceholders["clientLabel"] = if (localPreview) "Hermes 本机预览" else "@string/app_name"
        manifestPlaceholders["networkPolicy"] = if (localPreview) "@xml/local_network" else "@xml/remote_network"
        manifestPlaceholders["gatewayId"] = "app.hermes.android.gateway"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            storeFile = releaseKeystoreFile?.let { file(it) }
            storePassword = releaseKeystorePass
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeystorePass
        }
    }

    buildTypes {
        debug {
            manifestPlaceholders["gatewayId"] = "app.hermes.android.gateway.debug"
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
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

ktlint {
    android = true
    ignoreFailures = false
    baseline = file("ktlint-baseline.xml")
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.reorderable)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.okhttp)
    implementation(libs.commonmark)
    implementation(libs.commonmark.tables)
    implementation(libs.commonmark.strikethrough)
    implementation(libs.commonmark.task.list)
    implementation(libs.androidsvg)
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
