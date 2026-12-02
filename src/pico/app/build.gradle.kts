plugins {
    id("com.android.application")
}

android {
    namespace = "com.openminis.pico"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.openminis.pico"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "3.0.0-pico"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkReleaseBuilds = false
    }

    packaging {
        dex {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("/META-INF/**")
        }
    }
}

dependencies {
    // ZERO external dependencies — pure Android Framework SDK + Java 17!
}
