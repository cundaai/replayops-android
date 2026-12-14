// The demo app built the way an app on the newest toolchain is built: Android
// Gradle Plugin 9, compileSdk 37.1, Compose UI 1.13 (BOM 2026.12.00), with the
// SDK as the release AAR the main build makes. It checks that Compose masking
// still works on the newest Compose, where reading Compose's internals breaks
// first. See README.md.
pluginManagement {
  repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
  repositories { google(); mavenCentral() }
}
rootProject.name = "replayops-compose-latest"
