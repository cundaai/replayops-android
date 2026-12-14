# Compose on the newest toolchain

The demo app (`../demo`) built with Android Gradle Plugin 9, compileSdk 37.1 and
Jetpack Compose UI 1.13 (BOM 2026.12.00), against the SDK's release AAR. The
SDK itself is built with the main project's older toolchain, the way it is
released; this checks that an app on the newest Compose still gets its text
fields, password fields and `Modifier.replayOpsMask()` composables masked.

```bash
cd mobile/android
gradle :replayops:assembleRelease                      # JDK 17, Gradle 8.13
cd compose-latest
gradle :assembleDebug -Pro.project=… -Pro.key=… -Pro.endpoint=http://10.0.2.2:4100   # JDK 21, Gradle 9
adb install -r build/outputs/apk/debug/replayops-compose-latest-debug.apk
adb shell am start -n ai.replayops.demo/.DiagnosticsActivity --es action fill
adb shell am start -n ai.replayops.demo/.PinPadActivity
```

Needs the Android 37.1 platform (`sdkmanager "platforms;android-37.1"`): Compose 1.13 asks for it.
