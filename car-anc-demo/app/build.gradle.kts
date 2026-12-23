plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.carnc"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.carnc"
        // 26+ so AudioTrack.PERFORMANCE_MODE_LOW_LATENCY is available.
        // Android Automotive OS itself only ships on API 28+ anyway.
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    testImplementation("junit:junit:4.13.2")

    // Only needed if you move optional/CarApiRpmSource.kt into the main
    // source set -- it talks to the vehicle over android.car.*, which isn't
    // on Maven Central. See README.md, "Wiring up real vehicle RPM", for
    // where to get a car-lib stub jar. Leave this commented out (and
    // CarApiRpmSource.kt where it is) if you just want SimulatedRpmSource.
    // compileOnly(files("libs/android.car-stubs.jar"))
}
