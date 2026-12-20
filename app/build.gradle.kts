import com.android.build.api.variant.HostTestBuilder

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

ksp {
    arg("room.schemaLocation", layout.projectDirectory.dir("schemas").asFile.absolutePath)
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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // LocalData uses fixed Keystore aliases. Instrument only a separate application UID.
    buildTypes {
        create("storageCheck") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".storagecheck"
            matchingFallbacks += "debug"
        }
    }
    testBuildType = "storageCheck"
    sourceSets.getByName("androidTest").assets.srcDir("schemas")
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    sourceSets {
        getByName("test").kotlin.srcDir("src/testShared/java")
        getByName("androidTest").kotlin.srcDir("src/testShared/java")
    }
}

// Keep instrumentation on the isolated APK, and run JVM tests against Debug as well.
androidComponents {
    beforeVariants(selector().withBuildType("debug")) { variant ->
        variant.hostTests.getValue(HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
}

dependencies {
    val roomVersion = "2.7.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")
    androidTestImplementation("androidx.room:room-testing:$roomVersion")

    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.collection:collection:1.5.0")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.compose.foundation:foundation:1.7.8")
    implementation("androidx.compose.ui:ui:1.7.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("io.ktor:ktor-client-core:3.4.4")
    implementation("io.ktor:ktor-client-okhttp:3.4.4")
    implementation("com.squareup.okhttp3:okhttp") // Version supplied by ktor-client-okhttp.
    implementation("com.squareup.okio:okio:3.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("io.ktor:ktor-client-mock:3.4.4")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.3.2")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("io.ktor:ktor-client-mock:3.4.4")
    androidTestImplementation("androidx.navigation:navigation-testing:2.9.8")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.9.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.9.0")
    add("storageCheckImplementation", "androidx.compose.ui:ui-test-manifest:1.9.0")
    androidTestImplementation("junit:junit:4.13.2")
}
