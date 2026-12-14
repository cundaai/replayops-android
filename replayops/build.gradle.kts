plugins {
  id("com.android.library")
  id("org.jetbrains.kotlin.android")
  `maven-publish`
  signing
}

// Maven coordinates: ai.replayops:replayops-android:<version>. The version follows the SDK's
// own ReplayOps.SDK_VERSION unless -PreplayopsVersion=… overrides it, so the artifact and the
// version the SDK reports to the collector cannot drift apart.
group = "ai.replayops"
version = providers.gradleProperty("replayopsVersion").orElse(
  provider {
    Regex("SDK_VERSION = \"([^\"]+)\"")
      .find(file("src/main/kotlin/ai/replayops/sdk/ReplayOps.kt").readText())!!.groupValues[1]
  },
).get()

android {
  namespace = "ai.replayops.sdk"
  compileSdk = 35

  defaultConfig {
    // PixelCopy (the accurate way to grab a window) lands in 26; below that the
    // SDK falls back to drawing the view hierarchy onto a canvas.
    minSdk = 21
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlinOptions { jvmTarget = "17" }
  testOptions { unitTests.isReturnDefaultValues = true }
  publishing {
    // Maven Central requires a sources and a javadoc jar next to the AAR.
    singleVariant("release") { withSourcesJar(); withJavadocJar() }
  }
}

publishing {
  publications {
    register<MavenPublication>("release") {
      artifactId = "replayops-android"
      afterEvaluate { from(components["release"]) }
      // Everything Maven Central requires of a POM (name, description, url,
      // license, developer, scm), so publishing there needs no change here.
      pom {
        name.set("ReplayOps Android SDK")
        description.set("Session replay, crash and performance capture for native Android apps")
        url.set("https://replayops.ai")
        licenses {
          license {
            // The same license as the browser SDK on npm (@replayops/sdk).
            name.set("MIT License")
            url.set("https://opensource.org/licenses/MIT")
          }
        }
        developers {
          developer {
            id.set("replayops")
            name.set("ReplayOps")
            url.set("https://replayops.ai")
          }
        }
        scm {
          url.set(providers.gradleProperty("replayopsScmUrl").orElse("https://github.com/replayops/replayops-android").get())
        }
      }
    }
  }
  repositories {
    // A plain Maven repository on disk: mobile/package-sdks.sh zips it for a customer, who
    // uploads it to their own Nexus/Artifactory or points Gradle at the unzipped folder.
    maven {
      name = "bundle"
      url = uri(layout.buildDirectory.dir("maven-bundle"))
    }
  }
}

// Signing is required by Maven Central and skipped everywhere else, so local
// builds and the on-prem bundle need no key. Two ways to supply one:
//  - -PsigningGpgKey=<KEY_ID>: signs through the local gpg and its agent; the
//    passphrase is asked for in gpg's own dialog and never passes through Gradle.
//  - -PsigningKey=<armored key> -PsigningPassword=… (or ORG_GRADLE_PROJECT_*),
//    for a CI machine without gpg.
signing {
  val gpgKey = providers.gradleProperty("signingGpgKey").orNull
  val key = providers.gradleProperty("signingKey").orNull
  isRequired = gpgKey != null || key != null
  when {
    gpgKey != null -> {
      project.extra["signing.gnupg.keyName"] = gpgKey
      project.extra["signing.gnupg.executable"] = "gpg"
      useGpgCmd()
      sign(publishing.publications)
    }
    key != null -> {
      useInMemoryPgpKeys(key, providers.gradleProperty("signingPassword").orNull)
      sign(publishing.publications)
    }
  }
}

dependencies {
  // compileOnly: apps that use OkHttp get the interceptor and keep their own
  // version; apps that don't never load the class and gain no dependency.
  compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
  // compileOnly for the same reason: Compose apps get their text fields
  // masked through the semantics tree, other apps never load the class.
  compileOnly("androidx.compose.ui:ui-android:1.6.8")
  testImplementation("junit:junit:4.13.2")
  // android.jar's org.json is a stub in unit tests; the real one is needed.
  testImplementation("org.json:json:20240303")
}
