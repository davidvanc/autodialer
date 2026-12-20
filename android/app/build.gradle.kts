plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "be.dhaeyer.autodialer"
    compileSdk = 35

    defaultConfig {
        applicationId = "be.dhaeyer.autodialer"
        // Vanaf Android 12 mag een app die niet de telefoon-app is meekijken met een gesprek.
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"

        // Het Rust-deel wordt enkel voor arm64 gebouwd: elke gsm van de laatste jaren.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // De tests draaien op de pc met het echte Rust-deel (autodialer.dll).
                it.systemProperty("java.library.path", System.getenv("AUTODIALER_HOST_LIB") ?: "")
                it.systemProperty("schermen", System.getenv("AUTODIALER_SCHERMEN") ?: "")
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
            }
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
