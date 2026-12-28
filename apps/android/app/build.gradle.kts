plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "app.doubao.wedged"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "app.doubao.wedged"
        minSdk = 37
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // [STORE-GATE: ANDROID-PLAY] Acquisition implementations live in separate source sets.
    flavorDimensions += "distribution"
    productFlavors {
        create("directDist") {
            dimension = "distribution"
            isDefault = true
            buildConfigField("boolean", "DIRECT_DIST", "true")
            buildConfigField("boolean", "STORE_COMPLIANT", "false")
        }
        create("storeCompliant") {
            dimension = "distribution"
            buildConfigField("boolean", "DIRECT_DIST", "false")
            buildConfigField("boolean", "STORE_COMPLIANT", "true")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.webkit)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
}
