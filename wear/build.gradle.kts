plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
}
val ainotifyDevBuild = providers.gradleProperty("ainotifyDevBuild").get()

android {
    namespace = "io.github.jerryskywalker.ainotify.wear"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "io.github.jerryskywalker.ainotify"
        minSdk = 30
        targetSdk = 36
        versionCode = providers.gradleProperty("ainotifyWearVersionCode").get().toInt()
        versionName = providers.gradleProperty("ainotifyVersion").get()
        resValue("string", "ainotify_app_label", "AINotify")
    }
    buildTypes.getByName("debug") {
        applicationIdSuffix = ".dev"
        versionNameSuffix = "-dev.$ainotifyDevBuild"
        resValue("string", "ainotify_app_label", "AINotify Dev")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation("com.google.zxing:core:3.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2025.09.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.wear.compose:compose-material:1.5.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
}
