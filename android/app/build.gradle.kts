plugins {
    id("com.android.application") version "9.2.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.10"
}

android {
    namespace = "io.nexora.mock"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.nexora.mock"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1-mock"
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.04.01"))
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.glance:glance-appwidget:1.1.1")
    implementation("androidx.work:work-runtime-ktx:2.11.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.github.mwiede:jsch:2.28.9")
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
    implementation("org.connectbot:termlib:0.2.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
