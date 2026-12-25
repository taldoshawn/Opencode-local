plugins {
    id("opencode.android.application")
}

// The languages the app is translated into (docs/translating.md).
val appLanguages = listOf(
    "en", "am", "az", "bg", "bn", "bs", "ca", "cs", "da", "de", "dz", "el", "es", "et", "fi", "fo",
    "fr", "hi", "hr", "hu", "hy", "in", "is", "it", "ja", "ka", "km", "ko", "lo", "lt", "lv", "mk",
    "mn", "ms", "my", "nb", "ne", "nl", "pl", "pt-rBR", "ro", "ru", "si", "sk", "sl", "sq", "sr",
    "sv", "tg", "th", "tk", "tr", "uk", "uz", "vi", "zh-rCN", "zh-rTW",
)

val localPreview = providers.gradleProperty("standaloneLocalPreview").map(String::toBoolean).getOrElse(false)

android {
    namespace = "ai.opencode.app"
    testBuildType = providers.gradleProperty("standaloneTestBuildType").getOrElse("debug")
    defaultConfig {
        applicationId = "ai.opencode.standalone"
        manifestPlaceholders["appLabelResource"] = "@string/app_local_app_name"
        buildConfigField("String", "STANDALONE_ABI", "\"${providers.gradleProperty("standaloneTestAbi").getOrElse("arm64-v8a")}\"")
        ndk {
            val testAbi = providers.gradleProperty("standaloneTestAbi").orNull
            abiFilters += testAbi ?: "arm64-v8a"
            if (testAbi == null && (providers.gradleProperty("standalonePermanent").orNull == "true" ||
                    providers.gradleProperty("standaloneUniversal").orNull == "true")) {
                abiFilters += "armeabi-v7a"
            }
        }
        // CI stamps builds so testers can tell them apart: the version code (each build installs
        // over the last), the release's version (OC_VERSION_NAME) for releases, else the short
        // commit SHA in the name.
        versionCode = providers.environmentVariable("OC_VERSION_CODE").orNull?.toIntOrNull() ?: 1
        versionName = providers.environmentVariable("OC_VERSION_NAME").orNull
            ?: ("0.1.0" + (providers.environmentVariable("OC_VERSION_SUFFIX").orNull?.let { "-$it" } ?: ""))
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/*.so" } }
    // The release bundle is built unsigned; release.yml signs it with the Play upload key.
    signingConfigs.getByName("debug") {
        storeFile = rootProject.file(".local/debug.keystore")
        if (localPreview) {
            val previewStore = providers.environmentVariable("OC_PREVIEW_KEYSTORE").orNull
                ?.let(rootProject::file) ?: rootProject.file(".local/opencode-preview.keystore")
            storeFile = previewStore
            providers.environmentVariable("OC_PREVIEW_STORE_PASSWORD").orNull?.let { storePassword = it }
            providers.environmentVariable("OC_PREVIEW_KEY_PASSWORD").orNull?.let { keyPassword = it }
            providers.environmentVariable("OC_PREVIEW_KEY_ALIAS").orNull?.let { keyAlias = it }
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = if (localPreview) ".harness" else ".recovery"
        }
        release {
            // R8 is what makes Compose fast in release: it strips the debug-only paths, inlines
            // and devirtualises the runtime. Libraries ship their own keep rules;
            // proguard-rules.pro holds workarounds.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // Independent test channel. No preview or production identity.
        create("lab") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            // Optional lower-memory compiler path for test machines where R8 cannot fit.
            // This changes only the Lab channel. Release and production retain their rules.
            if (providers.gradleProperty("standaloneLabNoShrink").orNull == "true") {
                isShrinkResources = false
                isMinifyEnabled = false
            }
            applicationIdSuffix = ".lab"
            versionNameSuffix = "-lab"
            isDebuggable = false
            isProfileable = true
            if (!localPreview) signingConfig = signingConfigs.getByName("debug")
        }
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            applicationIdSuffix = ".benchmark"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isProfileable = true
        }
        create("optimized") {
            val production = providers.gradleProperty("standaloneProduction").orNull == "true"
            initWith(getByName("release"))
            matchingFallbacks += "release"
            val version090 = providers.environmentVariable("OC_VERSION_NAME").orNull == "0.9.0"
            val version110 = providers.environmentVariable("OC_VERSION_NAME").orNull == "1.1.0"
            val version130 = providers.environmentVariable("OC_VERSION_NAME").orNull == "1.3.0"
            // Both permanent update tracks retain the identifiers shipped with Beta 3.
            val permanent = providers.gradleProperty("standalonePermanent").orNull == "true" ||
                providers.environmentVariable("OC_VERSION_NAME").orNull == "2.0.0-beta.3"
            val beta2 = providers.environmentVariable("OC_VERSION_NAME").orNull == "2.0.0-beta.2"
            val version200 = permanent || beta2 || providers.environmentVariable("OC_VERSION_NAME").orNull == "2.0.0-beta.1"
            val version140 = providers.environmentVariable("OC_VERSION_NAME").orNull == "1.4.0"
            if (production) require(!localPreview && (version090 || version110 || version130 || version140 || version200))
            if (version140 || version200) {
                require(production)
                val code = providers.environmentVariable("OC_VERSION_CODE").orNull
                if (permanent) {
                    require((code?.toIntOrNull() ?: 0) in 202..2100000000)
                    require(!providers.environmentVariable("OC_VERSION_NAME").orNull.isNullOrBlank())
                } else {
                    require(code == (if (beta2) "201" else if (version200) "200" else "104"))
                }
                require(providers.gradleProperty("standaloneTestAbi").getOrElse("arm64-v8a") == "arm64-v8a")
            }
            if (version130) {
                require(production && providers.environmentVariable("OC_VERSION_CODE").orNull == "103")
                require(providers.gradleProperty("standaloneTestAbi").getOrElse("arm64-v8a") == "arm64-v8a")
            }
            if (version110) {
                require(production && providers.environmentVariable("OC_VERSION_CODE").orNull == "101")
                require(providers.gradleProperty("standaloneTestAbi").getOrElse("arm64-v8a") == "arm64-v8a")
            }
            if (providers.gradleProperty("android10Compat").orNull == "true") versionNameSuffix = if (permanent) "-android10" else "-android10-fix2"
            applicationIdSuffix = when {
                permanent -> if (providers.gradleProperty("android10Compat").orNull == "true") ".compat10.v200b3" else ".shared.v200b3"
                beta2 && providers.gradleProperty("android10Compat").orNull == "true" -> ".compat10.v200b2fix2"
                beta2 -> ".shared.v200b2"
                version200 && providers.gradleProperty("android10Compat").orNull == "true" -> ".compat10.v200b1"
                version200 -> ".shared.v200b1"
                providers.gradleProperty("android10Compat").orNull == "true" -> ".compat10"
                production -> if (version130 || version140 || version200) ".shared" else ".production"
                localPreview -> ".harness"
                else -> ".recovery"
            }
            if (version090) {
                require((production || localPreview) && providers.environmentVariable("OC_VERSION_CODE").orNull == "89")
                require(providers.gradleProperty("standaloneTestAbi").getOrElse("arm64-v8a") == "arm64-v8a")
            }
            signingConfig = if (version090 || version110 || version130 || version140 || version200) null else signingConfigs.getByName("debug")
            isDebuggable = false
            isProfileable = !production
        }
    }
    buildFeatures {
        aidl = true
        buildConfig = true
    }
    androidResources {
        noCompress += "zip"
        // Library (Material, AndroidX) translations are kept only for the app's own languages, so
        // their labels, e.g. a sheet's "Drag handle", never read in a language the app isn't in.
        localeFilters += appLanguages
        // Android's per-app language setting lists the languages that have a values-xx folder.
        generateLocaleConfig = true
    }
}

dependencies {
    implementation(libs.mlkit.text)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    testImplementation(libs.conscrypt.jvm)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    implementation(libs.okhttp)
    implementation(libs.conscrypt.android)
    implementation(libs.bcprov)
    implementation(libs.bcpkix)
    implementation(project(":core"))
    implementation(project(":server"))
    implementation(project(":feature:session"))
    implementation(project(":feature:transcript"))
    implementation(project(":feature:composer"))
    implementation(project(":feature:drawer"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:voice"))
    implementation(project(":feature:media"))
    implementation(project(":feature:system"))
    implementation(project(":devtools"))
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.adaptive)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.work.runtime)
    debugImplementation(libs.compose.ui.tooling)
    // TestIsolationGuard, WireFixture and the network block (see AGENTS.md "Tests").
    testImplementation(testFixtures(project(":server")))
    // AppWideWorkTests: real window stores, whose sends need Android's main looper.
    testImplementation(libs.robolectric)
    constraints {
        implementation(libs.androidx.fragment) {
            because("Firebase Messaging's Play services pull in fragment 1.1.0, which Google Play flags as outdated")
        }
        implementation(libs.androidx.navigationevent) {
            because("1.1.x throws when a popup closes during a predictive back gesture")
        }
    }
}

configurations.configureEach {
    if (name.contains("UnitTest")) exclude(group = "org.conscrypt", module = "conscrypt-android")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("java.library.path", rootProject.file(".local/native-host").absolutePath + System.getProperty("path.separator") + System.getProperty("java.library.path"))
}
