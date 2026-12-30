plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// One Firebase app serves the watch and the phone, so the file saved for the watch is used here too.
val firebase = file("google-services.json")
val fromWear = file("../wear/google-services.json")
if (fromWear.exists() && (!firebase.exists() || firebase.readText() != fromWear.readText())) fromWear.copyTo(firebase, overwrite = true)
if (firebase.exists()) apply(plugin = "com.google.gms.google-services")

android {
    namespace = "kindee.phone"
    compileSdk = 37
    defaultConfig {
        // The same as the watch app, on purpose: it is the one registered in Firebase.
        applicationId = "io.github.nattapatkatun_cmd.kindee"
        minSdk = 34   // Health Connect is part of the system from here on
        targetSdk = 36
        versionCode = 7
        versionName = "0.7"
    }
    sourceSets["main"].kotlin.directories.add("../shared/kotlin")
    // The launcher icon.
    sourceSets["main"].res.directories.add("../shared/res")
    buildFeatures { compose = true }
    // The main profile only. By default adb also installs into Secure Folder and other profiles, where
    // the copy finds no Google account and a Chrome that was never set up.
    installation { installOptions.addAll(listOf("--user", "0")) }
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.glance:glance-appwidget:1.2.0")
    implementation("androidx.glance:glance-material3:1.2.0")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("com.google.androidbrowserhelper:androidbrowserhelper:2.8.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.credentials:credentials:1.6.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.6.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")
    implementation(platform("com.google.firebase:firebase-bom:35.3.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.work:work-testing:2.12.0")
    testImplementation("androidx.test:core-ktx:1.7.0")
    testImplementation("androidx.compose.ui:ui-test-junit4:1.11.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.11.0")
}

// Screenshots: android/phone/build/screens
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.graphicsMode", "NATIVE")
}
