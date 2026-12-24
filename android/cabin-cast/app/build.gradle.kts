plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

import java.util.Properties

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

android {
    namespace = "me.twoto3.cabincast"
    compileSdk = 36

    defaultConfig {
        applicationId = "me.twoto3.cabincast"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        buildConfigField("int", "LOCAL_PORT", "8787")
        buildConfigField("String", "VIEWER_URL", "\"https://28to3.me/cast/\"")
        buildConfigField("String", "SIGNAL_URL", "\"${project.findProperty("cabinCastSignalUrl") ?: ""}\"")
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (keystorePropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
        viewBinding = true
    }
}

val copyViewer = tasks.register<Copy>("copyViewer") {
    from(rootProject.file("../../cast")) {
        include("index.html", "cast.css", "cast.js", "protocol.js", "config.js")
    }
    from(rootProject.file("../..")) {
        include("styles.css", "favicon.svg")
    }
    into(layout.projectDirectory.dir("src/main/assets/viewer"))
    filter { line ->
        line.replace("../styles.css", "styles.css")
            .replace("../favicon.svg", "favicon.svg")
            .replace("../index.html", "index.html")
            .replace("../privacy.html", "https://28to3.me/privacy.html")
    }
}

tasks.named("preBuild").configure { dependsOn(copyViewer) }

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.getstream:stream-webrtc-android:1.3.10")
}
