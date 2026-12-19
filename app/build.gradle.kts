plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "ru.schedulekemsu.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "ru.schedulekemsu.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 27
        versionName = "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.collection:collection:1.5.0")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.compose.foundation:foundation:1.7.8")
    implementation("androidx.compose.ui:ui:1.7.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("io.ktor:ktor-client-core:3.4.4")
    implementation("io.ktor:ktor-client-okhttp:3.4.4")
    implementation("com.squareup.okhttp3:okhttp") // Version supplied by ktor-client-okhttp.
    implementation("com.squareup.okio:okio:3.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("io.ktor:ktor-client-mock:3.4.4")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.3.2")
    testImplementation("junit:junit:4.13.2")
}
