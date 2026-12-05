import java.io.File
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wakesync.app.wear"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.wakesync.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 135
        versionName = "1.15.33"
    }

    // Give the Wear APK a distinct name so it isn't confused with the phone app's app-debug.apk.
    applicationVariants.all { variant ->
        variant.outputs.forEach { output ->
            output.outputFileName = "wakesync-wear-${variant.buildType.name}.apk"
        }
    }

    signingConfigs {
        create("release") {
            val keystorePropertiesFile = rootProject.file("keystore.properties")
            if (keystorePropertiesFile.exists()) {
                val keystoreProperties = Properties()
                keystoreProperties.load(FileInputStream(keystorePropertiesFile))
                val configuredStoreFile = keystoreProperties.getProperty("storeFile").trim()
                val configuredStore = File(configuredStoreFile)
                storeFile = when {
                    configuredStore.isAbsolute -> configuredStore
                    rootProject.file(configuredStoreFile).isFile -> rootProject.file(configuredStoreFile)
                    else -> rootProject.file("app").resolve(configuredStoreFile)
                }
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (rootProject.file("keystore.properties").exists()) signingConfig = signingConfigs.getByName("release")
        }
        debug {
            // Keep the same package id for debug and release: com.wakesync.app.
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn(rootProject.tasks.named("verifyReleaseSigning"))
    dependsOn(rootProject.tasks.named("verifyReleaseMetadata"))
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.concurrent:concurrent-futures:1.3.0")
    implementation("androidx.wear.tiles:tiles:1.6.0")
    implementation("androidx.wear.protolayout:protolayout:1.4.0")
    implementation("androidx.wear.protolayout:protolayout-material3:1.4.0")
    implementation("androidx.wear.protolayout:protolayout-expression:1.4.0")
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.3.0")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    debugImplementation("androidx.wear.tiles:tiles-renderer:1.6.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
