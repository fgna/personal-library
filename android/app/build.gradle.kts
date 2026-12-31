plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val booksUrl = providers.gradleProperty("booksUrl").orElse("").get()

android {
    namespace = "de.fgna.library"
    compileSdk = 34

    defaultConfig {
        applicationId = "de.fgna.library"
        minSdk = 26
        targetSdk = 34
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 2
        versionName = "0.2.0"
        buildConfigField("String", "BOOKS_URL", "\"${booksUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    val syncWebAssets by tasks.registering(Copy::class) {
        from(rootProject.projectDir.parentFile) {
            include("mobile.html")
            include("mobile-app.jsx")
            include("data.jsx")
            include("i18n.jsx")
            include("config.js")
            include("android-books-source.js")
            include("android-settings.js")
            include("android-network-diagnostics.js")
            include("android-metadata-diagnostics.js")
            include("android-scan-review-editor.js")
            include("android-author-case-normalizer.js")
            include("android-genre-taxonomy.js")
            include("android-book-editor.js")
            include("android-duplicates.js")
            include("android-duplicate-field-merge.js")
            include("android-ui-copy.js")
        }
        from(rootProject.projectDir.parentFile) {
            include("books.example.json")
            rename("books.example.json", "books.json")
        }
        into(layout.buildDirectory.dir("generated/webAssets/www"))
    }

    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/webAssets"))
    tasks.named("preBuild").configure { dependsOn(syncWebAssets) }
}

// Robolectric does not execute WebView JavaScript. Exercise the packaged UI handlers with Node
// as part of the same device-free Android unit-test command.
val testScanWebUi by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir.parentFile)
    commandLine("node", "--test", "tests/android-scan-lifecycle.test.cjs", "tests/android-model-settings.test.cjs")
}
tasks.withType<Test>().configureEach { dependsOn(testScanWebUi) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
}
