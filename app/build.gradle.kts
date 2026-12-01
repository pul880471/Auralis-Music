plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.pul.hiresplayer"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "dev.pul.hiresplayer"
        minSdk = 33
        targetSdk = 35
        versionCode = 4
        versionName = "1.3.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DHIRES_USE_LIBUSB=OFF"
                )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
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
        prefab = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

// Cargo NDK / Direct NDK LLVM integration: builds crates/hires-audio-core staticlib (.a) for Android ABIs before CMake links!
val rustCrateDir = rootProject.file("crates/hires-audio-core")
val jniLibsDir = file("src/main/jniLibs")

val buildRustAudioCore by tasks.registering {
    group = "build"
    description = "Compile crates/hires-audio-core staticlib for Android ABIs using Cargo + Android NDK"

    doLast {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val hostTag = if (isWin) "windows-x86_64" else if (System.getProperty("os.name").lowercase().contains("mac")) "darwin-x86_64" else "linux-x86_64"
        val ndkBin = File(android.ndkDirectory, "toolchains/llvm/prebuilt/$hostTag/bin")
        val cargoExe = if (isWin) {
            val homeCargo = File(System.getProperty("user.home"), ".cargo/bin/cargo.exe")
            if (homeCargo.exists()) homeCargo.absolutePath else "cargo"
        } else "cargo"
        val arExe = File(ndkBin, if (isWin) "llvm-ar.exe" else "llvm-ar").absolutePath

        val abiSpecs = listOf(
            Triple("arm64-v8a", "aarch64-linux-android", "aarch64-linux-android33-clang"),
            Triple("armeabi-v7a", "armv7-linux-androideabi", "armv7a-linux-androideabi33-clang"),
            Triple("x86_64", "x86_64-linux-android", "x86_64-linux-android33-clang")
        )

        abiSpecs.forEach { (abi, triple, clangBase) ->
            val linker = File(ndkBin, if (isWin) "$clangBase.cmd" else clangBase).absolutePath
            val envKey = triple.uppercase().replace("-", "_")
            exec {
                workingDir = rustCrateDir
                environment("CARGO_TARGET_${envKey}_LINKER", linker)
                environment("CARGO_TARGET_${envKey}_AR", arExe)
                commandLine(cargoExe, "build", "--release", "--lib", "--target", triple)
            }
            val srcLib = File(rustCrateDir, "target/$triple/release/libhires_audio_core.a")
            require(srcLib.exists()) { "Missing compiled Rust staticlib: $srcLib" }
            val dstDir = File(jniLibsDir, abi)
            dstDir.mkdirs()
            srcLib.copyTo(File(dstDir, "libhires_audio_core.a"), overwrite = true)
        }
    }
}

tasks.matching { it.name.startsWith("configureCMake") || it.name.startsWith("externalNativeBuild") }
    .configureEach {
        dependsOn(buildRustAudioCore)
    }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.documentfile)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)

    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.session)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Google Oboe Prefab (C++ low-latency AAudio fallback engine)
    implementation(libs.google.oboe)

    testImplementation(libs.junit)
}
