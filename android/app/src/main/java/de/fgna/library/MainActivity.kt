package de.fgna.library

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val modelStatusExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("library", MODE_PRIVATE) }
    private var pendingCapture: File? = null
    private val scanHandler = Handler(Looper.getMainLooper())
    private var scanId = 0L
    @Volatile private var scanActive = false
    private var scanFuture: Future<*>? = null
    private var scanTimeout: Runnable? = null
    private var restoreScanError = false
    private var waitingForPhoto = false
    private var scanUiScript: String? = null
    private var destroyed = false
    private var pendingScanSelection = ScanModelSelection()

    private val scanModelPreferences by lazy { ScanModelPreferences(prefs) }
    private fun selectedScanModel() = scanModelPreferences.read()
    private var pendingRecognition: JSONObject? = null
    @Volatile private var pendingMetadata: JSONObject? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deleteLegacyLocalModel()
        pendingCapture = savedInstanceState?.getString("scan_photo")?.let(::File)
        restoreScanError = savedInstanceState?.getBoolean("scan_interrupted") == true
        waitingForPhoto = savedInstanceState?.getBoolean("scan_waiting_for_photo") == true
        if (waitingForPhoto) {
            scanActive = true
            scanId++
            scanUiScript = "window.__bookScanStatus && window.__bookScanStatus('preparing', null, $scanId);"
        }
        val selected = selectedScanModel()
        pendingScanSelection = ScanModelSelection(
            savedInstanceState?.getString(ScanModelSelection.PREFERENCE_KEY) ?: selected.id,
            savedInstanceState?.getString(ScanModelSelection.PROFILE_KEY) ?: selected.profileId,
            savedInstanceState?.getString(ScanModelSelection.TEXT_PROFILE_KEY) ?: selected.textProfileId,
        )

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            addJavascriptInterface(BookSourceBridge(), "AndroidBookSource")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (restoreScanError) {
                        restoreScanError = false
                        beginScan("preparing")?.let { id ->
                            failScan(id, scanLanguage("Buchscan wurde unterbrochen. Bitte mit diesem Foto erneut versuchen.",
                                "Book scan was interrupted. Retry with this photo."))
                        }
                    } else scanUiScript?.let {
                        evaluate("window.__bookScanStatus && window.__bookScanStatus('preparing', null, $scanId); $it")
                    }
                }

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
            }
        }

        setContentView(webView)
        loadApp()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(ScanModelSelection.PREFERENCE_KEY, pendingScanSelection.id)
        outState.putString(ScanModelSelection.PROFILE_KEY, pendingScanSelection.profileId)
        outState.putString(ScanModelSelection.TEXT_PROFILE_KEY, pendingScanSelection.textProfileId)
        outState.putString("scan_photo", pendingCapture?.absolutePath)
        outState.putBoolean("scan_waiting_for_photo", waitingForPhoto)
        outState.putBoolean("scan_interrupted", !waitingForPhoto && (scanActive || pendingCapture?.let { it.isFile && it.length() > 0L } == true))
        super.onSaveInstanceState(outState)
    }

    private fun loadApp() {
        webView.loadUrl("https://appassets.androidplatform.net/assets/www/mobile.html")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQUEST_CAPTURE) {
            if (!scanActive || !waitingForPhoto) return
            waitingForPhoto = false
            if (resultCode == RESULT_OK) {
                val file = pendingCapture
                if (file != null && file.isFile && file.length() > 0L) identifyCapturedBook(file, scanId)
                else failScan(scanId, scanLanguage("Die Kamera hat kein Bild gespeichert. Bitte erneut aufnehmen.", "The camera saved no photo. Take another photo."))
            } else if (data?.getBooleanExtra(BookCameraActivity.EXTRA_CANCELLED, false) != false) {
                cancelScan()
            } else {
                failScan(scanId, scanLanguage("Fotoaufnahme fehlgeschlagen. Bitte Kamerazugriff prüfen und erneut aufnehmen.", "Photo capture failed. Check camera permission and take another photo."))
            }
            return
        }

        if (requestCode == REQUEST_PICK_BOOK_IMAGE) {
            if (!scanActive || !waitingForPhoto) return
            waitingForPhoto = false
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (uri != null) importBookPhoto(uri, scanId)
                else failScan(scanId, scanLanguage("Kein Foto ausgewählt. Bitte erneut versuchen.", "No photo selected. Try again."))
            } else cancelScan()
            return
        }

        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQUEST_IMPORT -> data?.data?.let(::importBooksJson)
            REQUEST_EXPORT -> data?.data?.let(::exportBooksJson)
        }
    }

    private fun importBooksJson(uri: Uri) {
        ioExecutor.execute {
            runCatching {
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: error("Could not read selected JSON file")
                validateJson(text)
                cacheFile().writeText(text, Charsets.UTF_8)
                prefs.edit().putBoolean(PREF_MANUAL_OVERRIDE, true).apply()
            }.onSuccess {
                runOnUiThread { loadApp() }
            }.onFailure { error ->
                showNativeError(error.message ?: "JSON import failed")
            }
        }
    }

    private fun exportBooksJson(uri: Uri) {
        ioExecutor.execute {
            runCatching {
                val text = activeJsonForExport()
                contentResolver.openOutputStream(uri, "wt")?.bufferedWriter(Charsets.UTF_8)?.use { it.write(text) }
                    ?: error("Could not write selected file")
            }.onFailure { error ->
                showNativeError(error.message ?: "JSON export failed")
            }
        }
    }

    private fun scanLanguage(de: String, en: String): String =
        if (prefs.getString("ui_language", "") == "de") de else en

    // Scan state is owned by the UI thread. Worker results are committed only for the current ID.
    private fun beginScan(stage: String): Long? {
        if (scanActive || destroyed) return null
        scanActive = true
        val id = ++scanId
        pendingRecognition = null
        pendingMetadata = null
        scanStatus(id, stage)
        return id
    }

    private fun scanStatus(id: Long, stage: String) {
        runOnUiThread {
            if (scanActive && scanId == id && !destroyed) {
                showScanScript("window.__bookScanStatus && window.__bookScanStatus(${JSONObject.quote(stage)}, null, $id);")
            }
        }
    }

    private fun armScanTimeout(id: Long) {
        scanTimeout?.let(scanHandler::removeCallbacks)
        scanTimeout = Runnable {
            if (!scanActive || scanId != id || destroyed) return@Runnable
            failScan(id, scanLanguage("Buchscan dauert zu lange. Bitte Verbindung und Android LLM Service prüfen und erneut versuchen.",
                "Book scan timed out. Check your connection and Android LLM Service and try again."))
            scanFuture?.cancel(true)
        }.also { scanHandler.postDelayed(it, 10 * 60 * 1000L) }
    }

    private fun failScan(id: Long, message: String) {
        runOnUiThread {
            if (!scanActive || scanId != id || destroyed) return@runOnUiThread
            scanActive = false
            waitingForPhoto = false
            scanTimeout?.let(scanHandler::removeCallbacks)
            pendingRecognition = null
            pendingMetadata = null
            val retry = pendingCapture?.let { it.isFile && it.length() > 0L } == true
            showScanScript("window.__bookScanResult && window.__bookScanResult(null, ${JSONObject.quote(message)}, $id, $retry);")
        }
    }

    private fun scanFailure(id: Long, error: Throwable) = failScan(id, when (error) {
        is LocalBookInference.SelectionFailure -> error.message.orEmpty()
        is SecurityException -> scanLanguage("Zugriff verweigert. Bitte Berechtigungen und Freigabe in Android LLM Service prüfen.",
            "Access denied. Check permissions and authorize Personal Library in Android LLM Service.")
        else -> scanLanguage("Buchscan fehlgeschlagen. Bitte Foto und Android LLM Service prüfen und erneut versuchen.",
            "Book scan failed. Check the photo and Android LLM Service and try again.")
    })

    private fun cancelScan(notify: Boolean = true, discardPhoto: Boolean = true) {
        val id = scanId
        scanActive = false
        waitingForPhoto = false
        scanUiScript = null
        scanFuture?.cancel(true)
        scanTimeout?.let(scanHandler::removeCallbacks)
        pendingRecognition = null
        pendingMetadata = null
        if (discardPhoto) {
            pendingCapture?.delete()
            pendingCapture = null
        }
        if (notify) evaluate("window.__bookScanStatus && window.__bookScanStatus('cancelled', null, $id);")
    }

    private fun importBookPhoto(uri: Uri, id: Long) {
        scanStatus(id, "preparing")
        armScanTimeout(id)
        scanFuture = ioExecutor.submit {
            var output: File? = null
            runCatching {
                val directory = File(cacheDir, "book-captures").apply { mkdirs() }
                val file = File.createTempFile("book-import-", ".jpg", directory)
                output = file
                contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { target -> input.copyTo(target) }
                } ?: error("Photo unreadable")
                require(file.length() > 0L)
                runOnUiThread {
                    if (scanActive && scanId == id && !destroyed) {
                        pendingCapture = file
                        identifyCapturedBook(file, id)
                    } else file.delete()
                }
            }.onFailure { error ->
                output?.delete()
                scanFailure(id, error)
            }
        }
    }

    private fun identifyCapturedBook(file: File, id: Long) {
        val selection = pendingScanSelection
        scanStatus(id, "preparing")
        armScanTimeout(id)
        scanFuture = ioExecutor.submit {
            runCatching {
                check(!Thread.currentThread().isInterrupted)
                require(file.isFile && file.length() > 0L)
                scanStatus(id, "recognizing")
                val recognized = parseRecognition(LocalBookInference.identify(file.absolutePath, selection))
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                scanStatus(id, "enriching")
                val enriched = BookMetadataEnricher.enrich(
                    recognized = recognized,
                    catalogJson = activeJsonForExport(),
                    userConfirmedIdentity = false,
                    selection = selection,
                )
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val result = ScannedMetadataPostProcessor.apply(recognized, enriched, selection)
                completeScan(id, recognized, result, if (result.optBoolean("_identity_verified", false)) "__bookScanResult" else "__bookIdentityResult")
            }.onFailure { scanFailure(id, it) }
        }
    }

    private fun completeScan(id: Long, recognized: JSONObject, result: JSONObject, callback: String) {
        runOnUiThread {
            if (!scanActive || scanId != id || destroyed) return@runOnUiThread
            scanActive = false
            waitingForPhoto = false
            scanTimeout?.let(scanHandler::removeCallbacks)
            pendingRecognition = JSONObject(recognized.toString())
            pendingMetadata = if (callback == "__bookIdentityResult") null else result
            sendEncodedCallback(callback, result, id)
        }
    }

    private fun enrichConfirmedBook(title: String, author: String) {
        val recognized = pendingRecognition?.let { JSONObject(it.toString()) } ?: JSONObject()
        val id = beginScan("enriching") ?: return
        val cleanTitle = title.trim()
        val cleanAuthor = author.trim()
        if (cleanTitle.isBlank()) {
            failScan(id, scanLanguage("Titel darf nicht leer sein.", "Title must not be empty."))
            return
        }
        val selection = pendingScanSelection
        recognized.put("title", cleanTitle)
        recognized.put("author", cleanAuthor)
        recognized.put("author_candidates", JSONArray().apply {
            if (cleanAuthor.isNotBlank()) put(cleanAuthor)
        })
        armScanTimeout(id)
        scanFuture = ioExecutor.submit {
            runCatching {
                val enriched = BookMetadataEnricher.enrich(
                    recognized = recognized,
                    catalogJson = activeJsonForExport(),
                    userConfirmedIdentity = true,
                    selection = selection,
                )
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val result = ScannedMetadataPostProcessor.apply(recognized, enriched, selection)
                completeScan(id, recognized, result, "__bookMetadataResult")
            }.onFailure { scanFailure(id, it) }
        }
    }

    private fun parseRecognition(raw: String): JSONObject {
        val cleaned = raw
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) throw LocalBookInference.SelectionFailure(scanLanguage(
            "Das Modell hat kein gültiges Buchergebnis geliefert. Bitte erneut versuchen.", "The model returned no valid book result. Try again."))
        val result = try { JSONObject(cleaned.substring(start, end + 1)) } catch (_: Exception) {
            throw LocalBookInference.SelectionFailure(scanLanguage("Ungültiges Buchergebnis. Bitte erneut versuchen.", "Invalid book result. Try again."))
        }
        if (result.opt("title") !is String || result.optString("title").isBlank()) throw LocalBookInference.SelectionFailure(scanLanguage(
            "Kein Buchtitel erkannt. Bitte ein deutlicheres Foto aufnehmen.", "No book title recognized. Take a clearer photo."))

        val candidates = JSONArray()
        val seen = linkedSetOf<String>()
        val rawCandidates = result.optJSONArray("author_candidates")
        if (rawCandidates != null) {
            for (i in 0 until rawCandidates.length()) {
                val value = rawCandidates.optString(i).trim()
                if (value.isNotBlank() && seen.add(value)) candidates.put(value)
            }
        }
        val author = result.optString("author", "").trim()
        if (author.isNotBlank() && seen.add(author)) candidates.put(author)
        result.put("author_candidates", candidates)
        result.put("author", author.ifBlank { candidates.optString(0, "") })
        result.put("language", result.optString("language", "").trim())
        val confidence = result.optDouble("confidence", 0.0).coerceIn(0.0, 1.0)
        result.put("confidence", confidence)
        return result
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (scanActive) { cancelScan(); return }
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        destroyed = true
        cancelScan(notify = false, discardPhoto = !isChangingConfigurations && !restoreScanError)
        ioExecutor.shutdownNow()
        modelStatusExecutor.shutdownNow()
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }

    inner class BookSourceBridge {
        @JavascriptInterface
        fun getDefaultBooksUrl(): String = BuildConfig.BOOKS_URL

        @JavascriptInterface
        fun isManualOverride(): Boolean = prefs.getBoolean(PREF_MANUAL_OVERRIDE, false)

        @JavascriptInterface
        fun getLanguage(): String = prefs.getString(PREF_LANGUAGE, "") ?: ""

        @JavascriptInterface
        fun setLanguage(value: String): Boolean {
            val lang = value.lowercase(Locale.ROOT)
            if (lang != "en" && lang != "de") return false
            prefs.edit().putString(PREF_LANGUAGE, lang).apply()
            runOnUiThread { loadApp() }
            return true
        }

        @JavascriptInterface
        fun getLlmModelStatus(): String {
            val selection = selectedScanModel()
            val future = modelStatusExecutor.submit<JSONObject> { LocalBookInference.modelStatus(selection) }
            return try {
                future.get(7, TimeUnit.SECONDS).toString()
            } catch (error: Exception) {
                future.cancel(true)
                JSONObject().put("selectedId", selection.id)
                    .put("selectedProfileId", selection.profileId).put("selectedTextProfileId", selection.textProfileId)
                    .put("status", if (error is TimeoutException) "TIMEOUT" else "SERVICE_ERROR")
                    .toString()
            }
        }

        @JavascriptInterface
        fun setLlmModelId(id: String): Boolean = scanModelPreferences.save(id)

        @JavascriptInterface
        fun setLlmScanProfile(profileId: String): Boolean =
            scanModelPreferences.save("", profileId)

        @JavascriptInterface
        fun setLlmTextProfile(profileId: String): Boolean =
            scanModelPreferences.saveText(profileId)

        @JavascriptInterface
        fun openLlmServiceSetup() {
            runOnUiThread {
                runCatching {
                    val launch = packageManager.getLaunchIntentForPackage("de.fgna.androidllmservice")
                    startActivity(launch ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/fgna/android-llm-service/releases")))
                }.onFailure { showNativeError("https://github.com/fgna/android-llm-service/releases") }
            }
        }

        @JavascriptInterface
        fun importBooks() {
            runOnUiThread {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                    }, REQUEST_IMPORT
                )
            }
        }

        @JavascriptInterface
        fun exportBooks() {
            runOnUiThread {
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "books.json")
                    }, REQUEST_EXPORT
                )
            }
        }

        @JavascriptInterface
        fun captureBook() {
            runOnUiThread {
                if (scanActive) return@runOnUiThread
                pendingCapture?.delete()
                pendingCapture = null
                pendingScanSelection = selectedScanModel()
                val id = beginScan("opening") ?: return@runOnUiThread
                waitingForPhoto = true
                runCatching {
                    val directory = File(cacheDir, "book-captures").apply { mkdirs() }
                    val output = File.createTempFile("book-", ".jpg", directory)
                    pendingCapture = output
                    startActivityForResult(
                        Intent(this@MainActivity, BookCameraActivity::class.java).apply {
                            putExtra(BookCameraActivity.EXTRA_OUTPUT_PATH, output.absolutePath)
                        }, REQUEST_CAPTURE,
                    )
                }.onFailure { scanFailure(id, it) }
            }
        }

        @JavascriptInterface
        fun chooseBookPhoto() {
            runOnUiThread {
                if (scanActive) return@runOnUiThread
                pendingCapture?.delete()
                pendingCapture = null
                pendingScanSelection = selectedScanModel()
                val id = beginScan("preparing") ?: return@runOnUiThread
                waitingForPhoto = true
                runCatching {
                    startActivityForResult(
                        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "image/*"
                        }, REQUEST_PICK_BOOK_IMAGE,
                    )
                }.onFailure { scanFailure(id, it) }
            }
        }

        @JavascriptInterface
        fun retryBookScan() {
            runOnUiThread {
                val id = beginScan("preparing") ?: return@runOnUiThread
                val file = pendingCapture
                if (file != null && file.isFile && file.length() > 0L) identifyCapturedBook(file, id)
                else failScan(id, scanLanguage("Foto nicht mehr verfügbar. Bitte erneut aufnehmen.", "Photo no longer available. Take another photo."))
            }
        }

        @JavascriptInterface
        fun cancelBookScan() { runOnUiThread { cancelScan() } }

        @JavascriptInterface
        fun enrichBookMetadata(title: String, author: String) {
            runOnUiThread { enrichConfirmedBook(title, author) }
        }

        @JavascriptInterface
        fun addRecognizedBook(title: String, author: String, force: Boolean): String {
            return runCatching {
                check(!scanActive && pendingMetadata != null) { "Please review a completed scan before saving." }
                val root = JSONObject(activeJsonForExport())
                val books = root.getJSONArray("books")
                val duplicate = findDuplicate(books, title, author)
                if (duplicate != null && !force) {
                    return@runCatching JSONObject()
                        .put("ok", false)
                        .put("duplicate", true)
                        .put("existingTitle", duplicate.optString("title"))
                        .put("existingAuthor", duplicate.optString("author"))
                        .toString()
                }

                val book = pendingMetadata?.let { JSONObject(it.toString()) } ?: newBook(title.trim(), author.trim())
                book.put("title", title.trim())
                book.put("author", author.trim())
                ensureCompleteSchema(book)
                books.put(book)
                saveCatalog(root)
                pendingRecognition = null
                pendingMetadata = null
                pendingCapture?.delete()
                pendingCapture = null
                scanUiScript = null
                JSONObject().put("ok", true).put("duplicate", false).toString()
            }.getOrElse { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "Buch konnte nicht gespeichert werden").toString()
            }
        }

        @JavascriptInterface
        fun findDuplicateBooks(): String {
            return runCatching {
                val books = JSONObject(activeJsonForExport()).getJSONArray("books")
                val groups = DuplicateMatcher.findGroups(books)
                var duplicateCount = 0
                for (i in 0 until groups.length()) {
                    duplicateCount += groups.getJSONObject(i).getJSONArray("entries").length() - 1
                }
                JSONObject()
                    .put("ok", true)
                    .put("groups", groups)
                    .put("groupCount", groups.length())
                    .put("duplicateCount", duplicateCount)
                    .toString()
            }.getOrElse { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "Duplikatsuche fehlgeschlagen").toString()
            }
        }

        @JavascriptInterface
        fun deleteBookEntries(indicesJson: String): String {
            return runCatching {
                val indices = parseIndices(indicesJson)
                require(indices.isNotEmpty()) { "Keine Einträge ausgewählt." }

                val root = JSONObject(activeJsonForExport())
                val books = root.getJSONArray("books")
                indices.forEach { require(it < books.length()) { "Katalog wurde zwischenzeitlich geändert." } }
                indices.sortedDescending().forEach { books.remove(it) }
                saveCatalog(root)

                JSONObject().put("ok", true).put("deleted", indices.size).toString()
            }.getOrElse { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "Einträge konnten nicht gelöscht werden").toString()
            }
        }

        @JavascriptInterface
        fun mergeBookEntries(indicesJson: String, mergedBookJson: String): String {
            return runCatching {
                val indices = parseIndices(indicesJson)
                require(indices.size >= 2) { "Mindestens zwei Einträge zum Zusammenführen auswählen." }
                val merged = JSONObject(mergedBookJson)
                require(merged.optString("title").isNotBlank()) { "Titel darf nicht leer sein." }
                ensureCompleteSchema(merged)

                val root = JSONObject(activeJsonForExport())
                val books = root.getJSONArray("books")
                indices.forEach { require(it < books.length()) { "Katalog wurde zwischenzeitlich geändert." } }
                indices.sortedDescending().forEach { books.remove(it) }
                books.put(merged)
                saveCatalog(root)

                JSONObject().put("ok", true).put("merged", indices.size).toString()
            }.getOrElse { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "Einträge konnten nicht zusammengeführt werden").toString()
            }
        }

        @JavascriptInterface
        fun updateBookEntry(index: Int, bookJson: String): String {
            return runCatching {
                val root = JSONObject(activeJsonForExport())
                val books = root.getJSONArray("books")
                require(index in 0 until books.length()) { "Eintrag nicht gefunden." }

                val updated = JSONObject(bookJson)
                require(updated.optString("title").isNotBlank()) { "Titel darf nicht leer sein." }
                ensureCompleteSchema(updated)
                books.put(index, updated)
                saveCatalog(root)

                JSONObject().put("ok", true).toString()
            }.getOrElse { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "Eintrag konnte nicht geändert werden").toString()
            }
        }

        @JavascriptInterface
        fun reloadLibrary() {
            runOnUiThread { loadApp() }
        }

        @JavascriptInterface
        fun useRemoteBooks() {
            prefs.edit().putBoolean(PREF_MANUAL_OVERRIDE, false).apply()
            runOnUiThread { loadApp() }
        }

        @JavascriptInterface
        fun requestBooks(url: String, requestId: String) {
            ioExecutor.execute {
                if (prefs.getBoolean(PREF_MANUAL_OVERRIDE, false)) {
                    val imported = runCatching { cacheFile().takeIf(File::isFile)?.readText(Charsets.UTF_8) }.getOrNull()
                    if (!imported.isNullOrBlank()) {
                        resolve(requestId, imported, null)
                        return@execute
                    }
                    prefs.edit().putBoolean(PREF_MANUAL_OVERRIDE, false).apply()
                }

                try {
                    val json = downloadAndValidate(url)
                    cacheFile().writeText(json, Charsets.UTF_8)
                    resolve(requestId, json, null)
                } catch (networkError: Exception) {
                    val cached = runCatching { cacheFile().takeIf(File::isFile)?.readText(Charsets.UTF_8) }.getOrNull()
                    if (!cached.isNullOrBlank()) {
                        resolve(requestId, cached, null)
                    } else {
                        resolve(requestId, null, networkError.message ?: "books.json sync failed")
                    }
                }
            }
        }

        private fun downloadAndValidate(value: String): String {
            val parsed = URL(value)
            require(parsed.protocol == "https" || parsed.protocol == "http") { "booksUrl must use http or https" }

            val connection = (parsed.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                useCaches = false
            }

            try {
                val status = connection.responseCode
                require(status in 200..299) { "books.json HTTP $status" }
                val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                validateJson(text)
                return text
            } finally {
                connection.disconnect()
            }
        }

        private fun resolve(requestId: String, json: String?, error: String?) {
            val base64 = json?.let {
                Base64.encodeToString(it.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            }
            val script = "window.__bookSourceResolve(${JSONObject.quote(requestId)}, ${JSONObject.quote(base64)}, ${JSONObject.quote(error)});"
            runOnUiThread { webView.evaluateJavascript(script, null) }
        }
    }

    private fun showScanScript(script: String) {
        scanUiScript = script
        evaluate(script)
    }

    private fun sendEncodedCallback(functionName: String, payload: JSONObject, id: Long) {
        val encoded = Base64.encodeToString(payload.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        showScanScript("window.$functionName && window.$functionName(${JSONObject.quote(encoded)}, null, $id, true);")
    }

    private fun parseIndices(indicesJson: String): LinkedHashSet<Int> {
        val requested = JSONArray(indicesJson)
        val indices = linkedSetOf<Int>()
        for (i in 0 until requested.length()) {
            val index = requested.optInt(i, -1)
            if (index >= 0) indices.add(index)
        }
        return indices
    }

    private fun saveCatalog(root: JSONObject) {
        cacheFile().writeText(root.toString(2), Charsets.UTF_8)
        prefs.edit().putBoolean(PREF_MANUAL_OVERRIDE, true).apply()
    }

    private fun findDuplicate(books: JSONArray, title: String, author: String): JSONObject? {
        val targetTitle = normalize(title)
        val targetAuthor = normalize(author)
        for (index in 0 until books.length()) {
            val book = books.optJSONObject(index) ?: continue
            if (normalize(book.optString("title")) != targetTitle) continue
            val existingAuthor = normalize(book.optString("author"))
            if (targetAuthor.isBlank() || existingAuthor.isBlank() || targetAuthor == existingAuthor) return book
        }
        return null
    }

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace("\\p{M}+".toRegex(), "")
        .lowercase(Locale.ROOT)
        .replace("[^a-z0-9]+".toRegex(), " ")
        .trim()

    private fun newBook(title: String, author: String): JSONObject = JSONObject().apply {
        put("title", title)
        put("original_title", JSONObject.NULL)
        put("author", author)
        put("genre", JSONArray())
        put("language", "")
        put("keywords", JSONArray())
        put("summary", "")
        put("summary_en", JSONObject.NULL)
        put("read", JSONObject.NULL)
        put("year_published", JSONObject.NULL)
        put("main_idea", JSONObject.NULL)
        put("main_idea_en", JSONObject.NULL)
        put("openlibrary_work_id", JSONObject.NULL)
        put("wikipedia_url", JSONObject.NULL)
        put("original_language", JSONObject.NULL)
        put("country_of_origin", JSONObject.NULL)
        put("period", JSONObject.NULL)
        put("rating", JSONObject.NULL)
        put("mood", JSONArray())
        put("series", JSONObject.NULL)
    }

    private fun ensureCompleteSchema(book: JSONObject) {
        val defaults = newBook(book.optString("title"), book.optString("author"))
        val keys = defaults.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!book.has(key)) book.put(key, defaults.get(key))
        }
        book.remove("confidence")
        book.remove("_identity_verified")
        book.remove("_bibliographic_match")
        book.remove("_author_candidates")
        book.remove("_metadata_sources")
        book.remove("_metadata_diagnostics")
    }

    private fun validateJson(text: String) {
        JSONObject(text).getJSONArray("books")
    }

    private fun activeJsonForExport(): String {
        val cached = cacheFile().takeIf(File::isFile)?.readText(Charsets.UTF_8)
        if (!cached.isNullOrBlank()) {
            validateJson(cached)
            return cached
        }
        return assets.open("www/books.json").bufferedReader(Charsets.UTF_8).use { it.readText() }.also(::validateJson)
    }

    private fun cacheFile() = File(filesDir, "books-cache.json")

    private fun deleteLegacyLocalModel() {
        val directory = File(noBackupFilesDir, "local-book-model")
        runCatching { File(directory, "model.litertlm").delete() }
        runCatching { File(directory, "model.litertlm.part").delete() }
        runCatching { directory.delete() }
    }

    private fun showNativeError(message: String) {
        evaluate("alert(${JSONObject.quote(message)});")
    }

    private fun evaluate(script: String) {
        runOnUiThread { if (::webView.isInitialized && !destroyed) webView.evaluateJavascript(script, null) }
    }

    companion object {
        private const val REQUEST_IMPORT = 1001
        private const val REQUEST_EXPORT = 1002
        private const val REQUEST_CAPTURE = 1004
        private const val REQUEST_PICK_BOOK_IMAGE = 1005
        private const val PREF_MANUAL_OVERRIDE = "manual_books_override"
        private const val PREF_LANGUAGE = "ui_language"
    }
}
