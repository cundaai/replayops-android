plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
  id("org.jetbrains.kotlin.plugin.compose")
}

android {
  namespace = "ai.replayops.demo"
  compileSdk = 35
  defaultConfig {
    applicationId = "ai.replayops.demo"
    minSdk = 24
    targetSdk = 35
    versionCode = 1
    versionName = "1.0.0"

    // Injected with -Pro.project=… -Pro.key=… so one APK can point at any
    // collector during verification.
    buildConfigField("String", "RO_PROJECT", "\"${project.findProperty("ro.project") ?: ""}\"")
    buildConfigField("String", "RO_KEY", "\"${project.findProperty("ro.key") ?: ""}\"")
    buildConfigField("String", "RO_ENDPOINT", "\"${project.findProperty("ro.endpoint") ?: "https://replayops.ai"}\"")
    buildConfigField("boolean", "RO_AUTOPILOT", (project.findProperty("ro.autopilot") ?: "false").toString())
    buildConfigField("boolean", "RO_CRASH", (project.findProperty("ro.crash") ?: "false").toString())
  }
  buildFeatures { buildConfig = true; compose = true }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlinOptions { jvmTarget = "17" }
  buildTypes {
    debug { isMinifyEnabled = false }
    // A release build is what customers ship, and R8 obfuscates it — which is
    // exactly the stack the retracer has to make readable again.
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("debug")
    }
  }
}

dependencies {
  implementation(project(":replayops"))
  implementation(platform("androidx.compose:compose-bom:2024.10.01"))
  implementation("androidx.activity:activity-compose:1.9.3")
  implementation("androidx.compose.material3:material3")
}
