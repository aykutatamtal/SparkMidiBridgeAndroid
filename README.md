# Spark MIDI Bridge (Android)

Android port of `SparkMidiBridge` (v1.2.0) to bridge USB / Bluetooth MIDI pedals directly to Positive Grid Spark amplifiers (Spark 40, Spark 2, Spark MINI, Spark GO) over BLE without needing a Windows PC.

## Build APK

### Option 1: GitHub Actions (No Android Studio needed)
1. Push this folder to a GitHub repository.
2. Go to the **Actions** tab and run **Build Android APK** (or push to `main`).
3. Download `SparkMidiBridge-debug-apk` (`app-debug.apk`) from the workflow run artifacts and install it on your Android phone.

### Option 2: Android Studio
1. Open `SparkMidiBridgeAndroid` in Android Studio.
2. Let Gradle sync, then select **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
