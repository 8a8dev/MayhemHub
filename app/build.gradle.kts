plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    // Kept unchanged so the new build installs as an update over existing APKs.
    applicationId = "com.aistudio.mayhemhub.vcpzrw"
    minSdk = 24
    targetSdk = 36
    versionCode = 2
    versionName = "1.1"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Release signing is only configured when a keystore is supplied, e.g.
  //   KEYSTORE_PATH=/path/upload.jks STORE_PASSWORD=... KEY_PASSWORD=... ./gradlew assembleRelease
  // Without it, assembleRelease produces an unsigned APK and debug builds use the
  // standard Android debug key, so a fresh clone always builds.
  val releaseKeystore = System.getenv("KEYSTORE_PATH")?.let { file(it) }
  if (releaseKeystore != null && releaseKeystore.exists()) {
    signingConfigs {
      create("release") {
        storeFile = releaseKeystore
        storePassword = System.getenv("STORE_PASSWORD")
        keyAlias = System.getenv("KEY_ALIAS") ?: "upload"
        keyPassword = System.getenv("KEY_PASSWORD")
      }
    }
  }

  buildTypes {
    release {
      // R8 is off until a minified build has been tested on a device; the keep rules
      // for the JavaScript bridge are already in proguard-rules.pro.
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfigs.findByName("release")?.let { signingConfig = it }
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
}

dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.webkit)
  testImplementation(libs.junit)
  debugImplementation(libs.androidx.compose.ui.tooling)
}
