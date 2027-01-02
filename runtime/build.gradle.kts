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
        buildConfigField("String", "PINNED_HOST_CERT_SHA256", "\"$escapedHostCertPins\"")
    }

    sourceSets.getByName("debug") {
        kotlin.directories.add(
            if (enableSyntheticGatewayFixture) {
                "src/syntheticFixture/kotlin"
            } else {
                "src/debugDisabled/kotlin"
            },
        )
    }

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
}
