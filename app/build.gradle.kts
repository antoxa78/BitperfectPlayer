import java.util.Properties
import java.security.KeyStore
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
}

// Read signing credentials from local.properties (which is gitignored).
val localProperties = Properties().apply {
    val localPropsFile = rootProject.file("local.properties")
    if (localPropsFile.exists()) {
        localPropsFile.inputStream().use { load(it) }
    }
}

fun prop(name: String): String? = localProperties.getProperty(name)
    ?: providers.gradleProperty(name).orNull

android {
    namespace = "com.antoxa78.bitperfectplayer"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.github.antoxa78.bitperfectplayer"
        minSdk = 28
        targetSdk = 36
        versionCode = 90
        versionName = "3.3.0-beta2"

        buildConfigField("long", "BUILD_TIME", "${System.currentTimeMillis()}L")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // ARM only. armeabi-v7a is here for 32-bit Android TV boxes (e.g. Xiaomi
            // Mi TV), which is what the 2.9.1 INSTALL_FAILED_NO_MATCHING_ABIS fix was
            // actually about. x86/x86_64 only ever served emulators, and they cost ~1 MB
            // of APK and a full extra copy of every native lib for no real device.
            // The NEON fast path in dsd_conv.c/sacd_pcm.c is aarch64- and
            // __ARM_NEON-guarded, with a scalar fallback, so dropping the x86 ABIs
            // leaves no unbuilt code path.
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                // The Monkey's Audio decoder is C++; link the STL into
                // libbitperfectplayer.so so the APK does not need an extra
                // libc++_shared.so.
                arguments.add("-DANDROID_STL=c++_static")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            storeFile = providers.gradleProperty("RELEASE_STORE_FILE").orNull?.let { file(it) }
            storePassword = providers.gradleProperty("RELEASE_STORE_PASSWORD").orNull
            keyAlias = providers.gradleProperty("RELEASE_KEY_ALIAS").orNull
            keyPassword = providers.gradleProperty("RELEASE_KEY_PASSWORD").orNull
        }
    }

    buildTypes {
        debug {
            // Distinguishes this build in Settings → About (reads versionName) so it
            // is obvious which APK is actually installed when comparing test results
            // against a release build. Same applicationId as release (no suffix) so
            // `adb install -r` upgrades in place and keeps settings/playlist/DAC
            // preferences instead of resetting them.
            //
            // A per-build marker can be added with -PTEST_BUILD=9 (→ "3.1.4-debug-9"):
            // a string of ad-hoc debug builds otherwise all report the same
            // versionName and About cannot tell them apart.
            versionNameSuffix = "-debug" + (prop("TEST_BUILD")?.let { "-$it" } ?: "")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.leanback)
    implementation(libs.jcifs.ng)
    // Pure-Java WavPack decoder (BSD-3-Clause), used by WavPackExtractor.
    // Bit-exact: each block's CRC-32 is verified against the value in its header.
    implementation(libs.javasound.wavpack)

    // decent-player userspace USB audio driver (vendored in third_party/)
    implementation(project(":decent-usb-audio-driver"))
    implementation(project(":decent-usb-audio-wrapper-media3"))

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}

// Validate only for release packaging; contributors can build debug without signing secrets.
val verifyReleaseIdentity = tasks.register("verifyReleaseIdentity") {
    doFirst {
        val signing = android.signingConfigs.getByName("release")
        val store = requireNotNull(signing.storeFile) { "Global RELEASE_STORE_FILE is required for distribution" }
        require(!signing.storePassword.isNullOrEmpty() && !signing.keyPassword.isNullOrEmpty() && !signing.keyAlias.isNullOrEmpty()) {
            "The global release signing configuration is incomplete"
        }
        val certificate = KeyStore.getInstance(store, signing.storePassword!!.toCharArray())
            .getCertificate(signing.keyAlias) ?: error("Global release certificate not found")
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        val expected = "4274337d884c7468183ad65993d1b05eb6e47ee47196f6c4365ffbd378776d86"
        check(digest.joinToString("") { "%02x".format(it) } == expected) {
            "Release signer does not match the distributed player"
        }
    }
}

tasks.matching { it.name in setOf("packageRelease", "signReleaseBundle", "validateSigningRelease") }.configureEach {
    dependsOn(verifyReleaseIdentity)
}

// Defensive version pin: keep the whole media3 stack on 1.5.1. The vendored
// decent-player wrapper also builds against 1.5.1, but pinning here guarantees
// no transitive path (a future wrapper bump or another media3 artifact) silently
// upgrades ExoPlayer/session/common out from under the AudioSink APIs the app
// relies on (verified against 1.5.1).
configurations.configureEach {
    resolutionStrategy {
        force(
            "androidx.media3:media3-exoplayer:1.5.1",
            "androidx.media3:media3-common:1.5.1",
            "androidx.media3:media3-session:1.5.1"
        )
    }
}
