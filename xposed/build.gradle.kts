plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.amahteru.locationspoofer.xposed"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
    }
    lint {
        disable += setOf("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
    }
}

dependencies {
    implementation(project(":core-geo"))
    compileOnly(libs.xposed.api)
    compileOnly(libs.androidx.annotation)
    testImplementation(libs.junit)
}
