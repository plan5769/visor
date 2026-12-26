plugins {
    id("visor.android.application")
    id("visor.android.compose")
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.macedonga.visor"

     defaultConfig {
        applicationId = "com.plan5769.visorcustom"
        // A release build takes both from its tag (.github/workflows/release.yml).
        versionCode = providers.environmentVariable("VISOR_VERSION_CODE").orNull?.toInt() ?: 1
        versionName = providers.environmentVariable("VISOR_VERSION_NAME").orNull ?: "0.1"
        buildConfigField("boolean", "TAGGED", providers.environmentVariable("VISOR_VERSION_NAME").isPresent.toString())
        val gitSha = runCatching {
            providers.exec {
                workingDir(rootDir)
                commandLine("git", "rev-parse", "--short=7", "HEAD")
                isIgnoreExitValue = true
            }.standardOutput.asText.get().trim()
        }.getOrNull()?.takeIf { it.matches(Regex("^[0-9a-fA-F]+$")) }
            ?: providers.environmentVariable("GITHUB_SHA").orNull?.take(7)?.takeIf { it.matches(Regex("^[0-9a-fA-F]+$")) }
            ?: "unknown"
        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
    }


    // The release key comes from the environment: the CI's secrets, or a shell that exports the same names.
    val keystore = providers.environmentVariable("VISOR_KEYSTORE").orNull?.let(::file)
        ?.takeIf { it.exists() }
    val keystorePassword = providers.environmentVariable("VISOR_KEYSTORE_PASSWORD").orNull
        ?: providers.environmentVariable("VISOR_KEY_PASS").orNull
    val keyAliasName = providers.environmentVariable("VISOR_KEY_ALIAS").orNull ?: "visor"

    signingConfigs {
        if (keystore != null && !keystorePassword.isNullOrBlank()) {
            create("release") {
                storeFile = keystore
                storePassword = keystorePassword
                keyAlias = keyAliasName
                keyPassword = keystorePassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-custom"
            ndk { abiFilters += listOf("arm64-v8a") }
        }

        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
            // Fold5 (arm64-v8a) only to keep APK size down.
            ndk { abiFilters += listOf("arm64-v8a") }
        }
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    // The glasses' model, stored uncompressed so the stage reads it without inflating.
    androidResources {
        noCompress += "glb"
        // Keep Korean and English UI resources only (does not affect translation or AI languages).
        localeFilters += listOf("ko", "en")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/{LICENSE*,NOTICE*,DEPENDENCIES}"
        }
    }
}

dependencies {
    implementation(project(":core:design"))
    implementation(project(":core:protocol"))
    implementation(project(":core:transport"))
    implementation(project(":core:session"))
    implementation(project(":core:identity"))
    implementation(project(":core:connection"))
    implementation(project(":core:media"))
    implementation(project(":core:settings"))
    implementation(project(":core:assistant"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.browser)
    implementation(libs.visor.kit)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)
    implementation(libs.androidx.media)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    implementation(libs.filament.android)
    implementation(libs.gltfio.android)

    // The Android build is the .aar; the module's main artifact is the desktop jar.
    implementation(libs.zstd.jni) {
        artifact {
            type = "aar"
            extension = "aar"
        }
    }

    implementation(libs.hilt.android)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    ksp(libs.hilt.compiler)

    // Shizuku: optional automatic force-stop / disable-user for Meta AI (com.facebook.stella).
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
