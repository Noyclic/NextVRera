import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.testing.Test

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.noyclic.literdsp"
    compileSdk = 36
    ndkVersion = "27.2.12479018"
    buildFeatures { prefab = true; buildConfig = true }
    defaultConfig {
        applicationId = "com.noyclic.literdsp"
        minSdk = 29
        targetSdk = 35
        versionCode = 5
        versionName = "0.5.0"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        buildConfigField("String", "QNN_RUNTIME_VERSION", "\"2.42.0\"")
        buildConfigField("String", "QNN_DELEGATE_VERSION", "\"2.42.0\"")
        buildConfigField("String", "TFLITE_VERSION", "\"2.17.0\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild {
            cmake { cppFlags += listOf("-std=c++17") }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging { resources { excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1") } }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation("org.tensorflow:tensorflow-lite:2.17.0")
    implementation("com.qualcomm.qti:qnn-runtime:2.42.0")
    implementation("com.qualcomm.qti:qnn-litert-delegate:2.42.0")
    testImplementation("junit:junit:4.13.2")
}


tasks.withType<Test>().configureEach {
    testLogging { showStandardStreams = true }
}
