plugins {
  id("com.android.application") version "9.3.1"
  // AGP 9 compiles Kotlin itself; only the Compose compiler plugin is added.
  id("org.jetbrains.kotlin.plugin.compose") version "2.3.21"
}

android {
  namespace = "ai.replayops.demo"
  compileSdk { version = release(37) { minorApiLevel = 1 } }
  defaultConfig {
    applicationId = "ai.replayops.demo"
    minSdk = 24
    targetSdk = 36
    versionCode = 1
    versionName = "1.0.0-compose-latest"
    buildConfigField("String", "RO_PROJECT", "\"${project.findProperty("ro.project") ?: ""}\"")
    buildConfigField("String", "RO_KEY", "\"${project.findProperty("ro.key") ?: ""}\"")
    buildConfigField("String", "RO_ENDPOINT", "\"${project.findProperty("ro.endpoint") ?: "https://replayops.ai"}\"")
    buildConfigField("boolean", "RO_AUTOPILOT", "false")
    buildConfigField("boolean", "RO_CRASH", "false")
  }
  buildFeatures { buildConfig = true; compose = true }
  // The demo's own sources, unchanged.
  sourceSets["main"].apply {
    manifest.srcFile("../demo/src/main/AndroidManifest.xml")
    kotlin.directories.add("../demo/src/main/kotlin")
    res.directories.add("../demo/src/main/res")
  }
}

dependencies {
  // ../gradle :replayops:assembleRelease first.
  implementation(files("../replayops/build/outputs/aar/replayops-release.aar"))
  implementation(platform("androidx.compose:compose-bom:2026.12.00"))
  implementation("androidx.activity:activity-compose:1.12.0")
  implementation("androidx.compose.material3:material3")
}
