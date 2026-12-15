plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.liu.momohelper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.liu.momohelper"
        minSdk = 26
        targetSdk = 34
        versionCode = 23
        versionName = "1.0.22"
    }

    buildTypes {
        getByName("debug") {
            isDebuggable = true
            isMinifyEnabled = false
        }
        getByName("release") {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // MQTT client (phone <-> relay server). No other third-party deps.
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
}
