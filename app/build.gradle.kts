import java.time.Duration

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.polaroidscanner.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.polaroidscanner.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"
    }

    signingConfigs {
        create("release") {
            val keystoreFile = file("${System.getProperty("user.home")}/.android/polaroid-scanner.jks")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = "polaroid_release_key"
                keyAlias = "polaroid"
                keyPassword = "polaroid_release_key"
            }
        }
    }

    buildTypes {
        release {
            val keystoreFile = file("${System.getProperty("user.home")}/.android/polaroid-scanner.jks")
            signingConfig = if (keystoreFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofSeconds(60))
}
