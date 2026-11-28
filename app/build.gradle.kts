plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sihoo.blendermcp"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.sihoo.blendermcp"
        minSdk = 26
        targetSdk = 35
        versionCode = 48
        versionName = "0.13.8-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.0-alpha13")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("io.github.dokar3:quickjs-kt-jvm:1.0.0-alpha13")
    implementation("com.google.android.filament:filament-android:1.56.0")
    implementation("com.google.android.filament:filamat-android:1.56.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("io.github.dokar3:quickjs-kt-android"))
            .using(module("io.github.dokar3:quickjs-kt-jvm:1.0.0-alpha13"))
    }
}
