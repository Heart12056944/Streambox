plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.streambox.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.streambox.app"
        minSdk = 25 // Fire OS 6
        targetSdk = 35
        // GitHub sets BUILD_NUMBER so each cloud build installs as an update over the last one.
        val build = (System.getenv("BUILD_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "1.0.$build"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Subtitles: OpenSubtitles.com knows the app by this. From the repo's Actions secrets.
        val subsKey = System.getenv("OPENSUBTITLES_KEY").orEmpty().filter { it.isLetterOrDigit() || it in "-_" }
        buildConfigField("String", "SUBS_KEY", "\"$subsKey\"")
    }

    // GitHub builds sign with your key from the repo's Actions secrets, so every version
    // installs over the last one. Local builds without it fall back to the debug key.
    val keystorePath = System.getenv("SIGNING_STORE_FILE")
    val keystorePassword = System.getenv("SIGNING_PASSWORD")
    val hasReleaseKey = !keystorePath.isNullOrBlank() && !keystorePassword.isNullOrBlank() && file(keystorePath).exists()
    signingConfigs {
        if (hasReleaseKey) {
            create("streambox") {
                storeFile = file(keystorePath!!)
                storePassword = keystorePassword
                keyAlias = "streambox"
                keyPassword = keystorePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (hasReleaseKey) "streambox" else "debug")
        }
    }
    // The phone download can update itself; the one for Fire TV doesn't ask for that permission.
    if (project.hasProperty("selfUpdate")) sourceSets["release"].manifest.srcFile("src/selfupdate/AndroidManifest.xml")
    // Fail the build if code uses something older Fire TV Sticks don't have.
    lint { fatal += "NewApi" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true // java.time on Fire OS 6
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")

    // Chromecast
    implementation("com.google.android.gms:play-services-cast-framework:21.5.0")
    implementation("androidx.mediarouter:mediarouter:1.7.0")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("com.google.zxing:core:3.5.3") // draws the TV setup QR code

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
