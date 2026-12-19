plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.multirec"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.multirec"
        minSdk = 29
        targetSdk = 34
        versionCode = 5
        versionName = "0.5"

        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Pure-Java LAME port, used to encode the MP3 mix
    implementation("de.sciss:jump3r:1.0.5")
}
