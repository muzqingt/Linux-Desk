plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "linux.desk"
    compileSdk = 36
    defaultConfig {
        applicationId = "linux.desk"
        minSdk = 24
        // Termux itself pins this: untrusted_app_29+ may not exec from its own
        // data dir, so a bundled userland would be useless (error=13).
        targetSdk = 28
        versionCode = 1
        versionName = "0.1"
    }
    androidResources {
        // The rootfs and prefix are already compressed archives; re-compressing
        // them only burns build time and disk.
        noCompress += listOf("bin", "zip", "gz")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
}

dependencies {
    implementation(project(":lorie"))
}
