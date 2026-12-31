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

In Android Settings, under Android LLM Service, select **Book scan model**. The default option uses the service's active on-device model as before. With service API 6 or newer you can choose imported local models or authorized image-capable LAN/server profiles discovered using the same Binder profile list as LocalChat. Network profile choices show the destination of book photos and metadata.

**Text enrichment** follows the scan model by default. You can explicitly choose another authorized text profile, including Pydantic AI and other agents. Agent profiles do not accept photographs; they are disabled for cover recognition and receive only text enrichment prompts with no tool capabilities. Stable profile IDs and local model IDs are stored in app preferences and snapshotted for the scan; the catalog and service's global choice remain unchanged.

To see network profiles, open Android LLM Service from Settings and authorize Personal Library as a client. LocalChat's approval does not grant another app access. Removal, revocation and unsupported capabilities require an explicit new choice. No credentials, models or server configuration are copied into Personal Library, and there is no silent fallback.

If the service is missing, cannot bind, has no ready model/provider, or lacks a required capability, the app surfaces an explicit error rather than silently falling back to another provider.

After capture, an in-context indicator remains visible through photo preparation, recognition via the selected model, and metadata enrichment. It ends at the editable review, cancellation, or a persistent error with retry/return-to-camera actions. Retry keeps the captured photo in private app cache and uses the same snapshotted selection; it never switches providers. Cancel or confirm the review before starting another scan. Cancelling, replacing the photo, or saving removes the retained capture. If Android recreates the activity during processing, an explicit interrupted-scan error lets you retry the retained photo. Each inference has a three-minute deadline; the entire recognition/enrichment attempt has a ten-minute deadline. No book is added until review confirmation.

LAN scan photos are sent as temporary upright JPEG copies, scaled to at most 1536 pixels on the longest edge, matching LocalChat and keeping requests below the service's 8 MiB image limit. Local scanning keeps the original bytes. The selected profile and the service's thinking setting are preserved.

Service errors distinguish known safe HTTP status, server authentication, TLS, timeout, reasoning and unreadable response diagnostics from image capability errors, without raw server responses, credentials or photo data. The investigation, synthetic reproduction and remaining device work for #49 are recorded in [LAN scan diagnosis](docs/issue-49-lan-scan-diagnosis.md). Metadata diagnostics show fixed status text instead of raw exception/query URLs.

Device-free regression tests require Node.js as well as the Android SDK and JDK; Gradle runs the packaged JavaScript UI tests alongside the JVM tests. Focused verification: from the repository root, run `node --test tests/android-model-settings.test.cjs tests/android-scan-lifecycle.test.cjs`. The delayed Binder and activity lifecycle regressions run without a device using `cd android && ./gradlew testDebugUnitTest --tests de.fgna.library.ScanInferenceTest --tests de.fgna.library.MainScanLifecycleTest --tests de.fgna.library.ScanModelSelectionTest assembleDebug`. With the Android SDK installed, run `cd android && ./gradlew testDebugUnitTest assembleDebug`. The mocked Binder routing and preference tests use `./gradlew connectedDebugAndroidTest` on an isolated emulator or test device.

## Local backup

The Android client contains local catalog backup support. Backups are runtime/user data and must remain outside the public repository.

## Shared web assets

Parts of the browser UI and catalog logic are shared with Android. The Android Gradle build packages the required root-level web assets into the APK so the two clients do not need separate copies of the same interface code.

When changing shared assets or catalog structure, verify both the browser interface and Android app remain compatible.
