@file:Suppress("UnstableApiUsage")

import groovy.json.JsonSlurper
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.room)
    alias(libs.plugins.ktfmt.gradle)
    id("com.chaquo.python")
}

val keystorePropertiesFile: File = rootProject.file("keystore.properties")

val splitApks = !project.hasProperty("noSplits")

val abiFilterList = (properties["ABI_FILTERS"] as String).split(';')

val baseVersionName = currentVersion.name
val currentVersionCode = currentVersion.code.toInt()

// The yt-dlp payload that ships in the APK (res/raw/ytdlp) is pinned in
// VENDOR_MANIFEST.json. It overrides the copy inside the youtubedl-android AAR.
val vendorManifestFile: File = rootProject.file("VENDOR_MANIFEST.json")
val ytdlpPayloadFile: File = file("src/main/res/raw/ytdlp")
// providers.fileContents registers the manifest as a configuration-cache input, so a bump
// can never reuse a stale expected SHA-256.
val vendorManifestText: String =
    providers.fileContents(rootProject.layout.projectDirectory.file("VENDOR_MANIFEST.json")).asText.get()
val ytdlpPin: Map<*, *> =
    ((JsonSlurper().parseText(vendorManifestText) as Map<*, *>)["nativeBinaries"] as List<*>)
        .map { it as Map<*, *> }
        .first { it["name"] == "yt-dlp" }
val ytdlpBaselineVersion = ytdlpPin["version"] as String
val ytdlpBaselineSha256 = ytdlpPin["sha256"] as String

val verifyYtdlpPayload by
    tasks.registering {
        group = "verification"
        description = "Fails when res/raw/ytdlp is not the payload VENDOR_MANIFEST.json pins."
        // Locals, not script properties: the configuration cache cannot serialize
        // references to the script object.
        val payload = ytdlpPayloadFile
        val expected = ytdlpBaselineSha256
        inputs.files(vendorManifestFile, payload)
        doLast {
            check(payload.isFile) { "Missing yt-dlp payload: $payload" }
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.readBytes())
            val actual = digest.joinToString("") { "%02x".format(it) }
            check(actual == expected) {
                "res/raw/ytdlp sha256 $actual does not match VENDOR_MANIFEST.json " +
                    "($expected). Run: python scripts/vendor_ytdlp.py verify"
            }
        }
    }

val qjsPin: Map<*, *> =
    ((JsonSlurper().parseText(vendorManifestText) as Map<*, *>)["nativeBinaries"] as List<*>)
        .map { it as Map<*, *> }
        .first { it["name"] == "QuickJS-ng" }
val qjsSha256ByAbi: Map<String, String> =
    (qjsPin["sha256ByAbi"] as Map<*, *>).entries.associate { (it.key as String) to (it.value as String) }

val verifyQjsPins by
    tasks.registering {
        group = "verification"
        description = "Fails when a bundled libqjs.so is missing or differs from VENDOR_MANIFEST.json."
        // Locals, not script properties: the configuration cache cannot serialize
        // references to the script object.
        val libsDir = file("src/main/jniLibs")
        val expectedByAbi = qjsSha256ByAbi
        inputs.files(vendorManifestFile, expectedByAbi.keys.map { File(libsDir, "$it/libqjs.so") })
        doLast {
            expectedByAbi.forEach { (abi, expected) ->
                val payload = File(libsDir, "$abi/libqjs.so")
                check(payload.isFile) { "Missing QuickJS payload: $payload" }
                val digest = MessageDigest.getInstance("SHA-256").digest(payload.readBytes())
                val actual = digest.joinToString("") { "%02x".format(it) }
                check(actual == expected) {
                    "$abi/libqjs.so sha256 $actual does not match VENDOR_MANIFEST.json ($expected)"
                }
            }
        }
    }

tasks.named("preBuild") { dependsOn(verifyYtdlpPayload, verifyQjsPins) }

chaquopy {
    defaultConfig {
        version = "3.13"
        val buildPythonPath =
            (project.findProperty("BUILD_PYTHON") as? String)
                ?: System.getenv("BUILD_PYTHON")
        if (!buildPythonPath.isNullOrBlank()) {
            buildPython(buildPythonPath)
        }
    }
}

android {
    compileSdk = 35

    if (keystorePropertiesFile.exists()) {
        val keystoreProperties = Properties()
        keystoreProperties.load(FileInputStream(keystorePropertiesFile))
        signingConfigs {
            create("githubPublish") {
                keyAlias = keystoreProperties["keyAlias"].toString()
                keyPassword = keystoreProperties["keyPassword"].toString()
                storeFile = rootProject.file(keystoreProperties["storeFile"]!!)
                storePassword = keystoreProperties["storePassword"].toString()
                // v3 carries the key-rotation proof, which UpdateVerifier's
                // lineage check needs; v2 stays on for older Android releases.
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildFeatures { buildConfig = true }

    // Reproducible releases: the Play "dependency metadata" block embeds a
    // build-stamped protobuf in the archive, so two builds of the same commit
    // would differ. Sleeve is not distributed through Play.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    defaultConfig {
        applicationId = "com.sleeve.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 204_010_400
        check(versionCode == currentVersionCode)

        versionName = baseVersionName
        buildConfigField("String", "YT_DLP_BASELINE_VERSION", "\"$ytdlpBaselineVersion\"")
        buildConfigField("String", "YT_DLP_BASELINE_SHA256", "\"$ytdlpBaselineSha256\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }

        // Chaquopy requires explicit abiFilters; also the ABI set for no-splits builds.
        ndk { abiFilters.addAll(abiFilterList) }

        if (splitApks) {
            splits {
                abi {
                    isEnable = true
                    reset()
                    include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
                    isUniversalApk = true
                }
            }
        } else {
            ndk { abiFilters.addAll(abiFilterList) }
        }
    }

    room { schemaDirectory("$projectDir/schemas") }
    ksp { arg("room.incremental", "true") }

    // One versionCode for every ABI artifact: switching artifacts must never look like a downgrade.
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("githubPublish")
            }
        }
        debug {
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("githubPublish")
            }
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // Label intentionally identical to release: "Sleeve" on screen, no suffix.
        }
    }

    flavorDimensions += "publishChannel"

    productFlavors {
        create("generic") {
            dimension = "publishChannel"
            isDefault = true
            buildConfigField("boolean", "ENABLE_IN_APP_UPDATER", "true")
        }

        create("githubPreview") {
            dimension = "publishChannel"
            applicationIdSuffix = ".preview"
            resValue("string", "app_name", "Sleeve Preview")
            buildConfigField("boolean", "ENABLE_IN_APP_UPDATER", "true")
        }

        create("fdroid") {
            dimension = "publishChannel"
            versionName = "$baseVersionName-(F-Droid)"
            buildConfigField("boolean", "ENABLE_IN_APP_UPDATER", "false")
        }
    }

    lint {
        disable.addAll(listOf("MissingTranslation", "ExtraTranslation", "MissingQuantity"))
        // CI runs :app:lintGenericDebug and must fail the build on lint errors.
        abortOnError = true
        checkReleaseBuilds = true
    }

    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "Sleeve-${defaultConfig.versionName}-${name}.apk"
        }
    }

    kotlinOptions { freeCompilerArgs = freeCompilerArgs + "-opt-in=kotlin.RequiresOptIn" }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        jniLibs.useLegacyPackaging = true
    }
    androidResources { generateLocaleConfig = true }

    namespace = "com.sleeve.app"
}

ktfmt { kotlinLangStyle() }

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":color"))

    implementation(libs.bundles.core)

    implementation(libs.androidx.lifecycle.runtimeCompose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.bundles.androidxCompose)
    implementation(libs.bundles.accompanist)

    implementation(libs.coil.kt.compose)

    implementation(libs.kotlinx.serialization.json)

    implementation(libs.koin.android)
    implementation(libs.koin.compose)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.okhttp)

    implementation(libs.bundles.youtubedlAndroid)
    implementation(libs.androidx.core.splashscreen)

    implementation(libs.mmkv)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.ext)
    androidTestImplementation(libs.androidx.test.espresso.core)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
