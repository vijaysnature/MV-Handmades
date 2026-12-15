# MV Handmades Orders — Android Studio project

This is a starter Android Studio project using the supplied `MainActivity.kt` and manifest.

## Required before building
1. Open the `android/` folder in Android Studio.
2. In Firebase Console → Project settings → Your apps, select the Android app with package `com.mvhandmades.orders`.
3. Download `google-services.json`.
4. Put it at `android/app/google-services.json` (same folder as `app/build.gradle.kts`'s `src` folder? No: exactly `android/app/google-services.json`).
5. Confirm Email/Password Authentication is enabled and the owner account exists.
6. Sync Gradle, install SDK Platform 36 and JDK 17.
7. Build → Build Bundle(s) / APK(s) → Build APK(s).

The generated APK is not included. Build it locally and test on the Realme 7 Pro (Android 12) and Samsung Galaxy A06 (Android 17).

## Notes
- `targetSdk = 35` is a conservative starter setting; review the current Google Play target API requirement before publishing to Play Store.
- The app uses a foreground Firestore listener plus WorkManager polling. Android battery restrictions and OEM background management can delay notifications; test with screen off and after reboot on both devices.
- This starter has not been compiled or device-tested in this environment.
