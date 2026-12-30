# Android app

The Android client lives in `android/`. It shares the Personal Library catalog format and visual assets with the web client, while adding native Android capabilities such as camera capture, local backup and Android LLM Service integration.

The website and Android app are independent clients. Users can use the Android app only, the website only, or both with the same portable JSON catalog format.

## Build

From the repository root:

```bash
cd android
./gradlew assembleDebug
```

The debug APK is written to:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

Install it on a connected device with:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Catalog data

The Android app supports the same catalog format as the web client, including JSON import/export. Real catalogs are user data and should not be committed to this public repository.

Use `books.example.json` in the repository root as a privacy-safe example of the format.

## Book photos and AI metadata extraction

The Android app includes a camera-based add-book workflow. Image identification and enrichment are delegated to the separate Android LLM Service through its Binder API.

In Android Settings, under Android LLM Service, select **Book scan model**. The default option uses the service's active model as before. With service API 6 or newer, you can select any imported on-device model by its display name. Choose a model that supports images. Personal Library stores only its stable ID in app preferences and uses that selection for the entire scan, including author recovery and text enrichment. The catalog and the service's global model selection are unchanged.

If a selected model is removed, update the selection in Settings. On older service versions, keep the service default or update Android LLM Service. Personal Library never substitutes a different model or a remote inference provider. It does not bundle model files, API keys or private model credentials.

If the service is missing, cannot bind, has no ready model/provider, or lacks a required capability, the app surfaces an explicit error rather than silently falling back to another provider.

Focused verification: from the repository root, run `node --test tests/android-model-settings.test.cjs`. With the Android SDK installed, run `cd android && ./gradlew testDebugUnitTest assembleDebug`. The mocked Binder routing and preference tests use `./gradlew connectedDebugAndroidTest` on an isolated emulator or test device.

## Local backup

The Android client contains local catalog backup support. Backups are runtime/user data and must remain outside the public repository.

## Shared web assets

Parts of the browser UI and catalog logic are shared with Android. The Android Gradle build packages the required root-level web assets into the APK so the two clients do not need separate copies of the same interface code.

When changing shared assets or catalog structure, verify both the browser interface and Android app remain compatible.
