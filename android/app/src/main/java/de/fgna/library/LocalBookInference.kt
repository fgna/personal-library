package de.fgna.library

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.IBinder
import android.os.RemoteException
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import de.fgna.androidllmservice.ILlmCallback
import de.fgna.androidllmservice.ILlmService
import de.fgna.androidllmservice.ILlmStreamCallback
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal object LocalBookInference {
    private const val TIMEOUT_SECONDS = 180L
    @Volatile private var appContext: Context? = null

    private enum class RequestKind { TEXT, IMAGE }

    fun install(context: Context) {
        appContext = context.applicationContext
    }

    private fun language(de: String, en: String): String =
        if (appContext?.getSharedPreferences("library", Context.MODE_PRIVATE)
                ?.getString("ui_language", "") == "de") de else en

    internal class SelectionFailure(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    internal fun invalidResult() = SelectionFailure(language(
        "Das Modell hat ein ungültiges Ergebnis geliefert. Bitte erneut versuchen.",
        "The model returned an invalid result. Try again."
    ))

    private fun apiVersion(service: ILlmService): Int = try {
        service.apiVersion
    } catch (error: RemoteException) {
        if (error is DeadObjectException || !service.asBinder().isBinderAlive) throw error
        // Older AIDL stubs do not implement this transaction.
        0
    }

    private fun models(service: ILlmService, api: Int): JSONArray =
        if (api >= 2) JSONArray(service.modelsJson) else JSONArray()

    private fun ids(models: JSONArray): List<String> = (0 until models.length())
        .mapNotNull { models.optJSONObject(it)?.optString("id")?.takeIf(String::isNotBlank) }

    private fun profiles(service: ILlmService, api: Int): JSONArray =
        if (api >= 2) JSONArray(service.providerProfilesJson) else JSONArray()

    internal fun parseProfiles(raw: JSONArray): List<ScanProviderProfile> =
        (0 until raw.length()).mapNotNull { index ->
            val item = raw.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            ScanProviderProfile(id, item.optBoolean("ready"), item.optBoolean("supportsText", true),
                item.optBoolean("supportsImage"), item.optString("type") == "agent" || id == "agent")
        }

    fun modelStatus(selection: ScanModelSelection): JSONObject {
        val status = JSONObject().put("selectedId", selection.id)
            .put("selectedProfileId", selection.profileId).put("selectedTextProfileId", selection.textProfileId)
        return try {
            withService { service ->
                val api = apiVersion(service)
                val available = models(service, api)
                val defaultReady = service.isModelReady
                val rawProfiles = profiles(service, api)
                val discovered = parseProfiles(rawProfiles)
                val scanState = if (selection.profileId == ScanModelSelection.PROFILE)
                    selection.status(api, ids(available), defaultReady)
                else selection.profileStatus(api, selection.profileId, true, discovered)
                val textState = when (selection.textProfileId) {
                    "" -> ScanModelSelection.Status.READY
                    ScanModelSelection.PROFILE -> if (defaultReady) ScanModelSelection.Status.READY else ScanModelSelection.Status.DEFAULT_NOT_READY
                    else -> selection.profileStatus(api, selection.textProfileId, false, discovered)
                }
                status.put("api", api).put("models", available).put("profiles", rawProfiles)
                    .put("activeName", service.activeModelName.orEmpty())
                    .put("scanStatus", scanState.name).put("textStatus", textState.name)
                    .put("status", if (scanState == ScanModelSelection.Status.READY) textState.name else scanState.name)
            }
        } catch (error: Exception) {
            status.put("status", when (error) {
                is ServiceUnavailable -> error.code
                else -> "SERVICE_ERROR"
            })
        }
    }

    private fun selectionError(code: String): String = when (code) {
        "OLD_API" -> language("Bitte Android LLM Service aktualisieren.", "Update Android LLM Service.")
        "PROFILE_REMOVED", "UNKNOWN_PROVIDER", "PROVIDER_ACCESS_DENIED" -> language(
            "Profil nicht verfügbar. Bitte Personal Library im Android LLM Service freigeben oder ein anderes Profil wählen.",
            "Profile unavailable. Authorize Personal Library in Android LLM Service or choose another profile.")
        "IMAGE_UNSUPPORTED" -> language("Dieses Profil unterstützt keine Fotos. Bitte ein bildfähiges Modell wählen.", "This profile does not support photos. Choose an image-capable model.")
        "TEXT_UNSUPPORTED" -> language("Dieses Profil unterstützt keinen Text.", "This profile does not support text.")
        else -> language("Profil oder Modell nicht bereit. Bitte Android LLM Service und Einstellungen prüfen.", "Profile or model not ready. Check Android LLM Service and Settings.")
    }

    private fun validate(service: ILlmService, selection: ScanModelSelection, image: Boolean): ScanModelSelection.Route {
        val target = if (!image && selection.textProfileId.isNotEmpty()) selection.textProfileId else selection.profileId
        val id = if (!image && selection.textProfileId.isNotEmpty()) "" else selection.id
        if (target == ScanModelSelection.PROFILE && id.isEmpty()) {
            check(service.isModelReady) { selectionError("DEFAULT_NOT_READY") }
            return ScanModelSelection.Route.Legacy
        }
        val api = apiVersion(service)
        val route = try {
            selection.route(api, image, if (target == ScanModelSelection.PROFILE) emptyList() else parseProfiles(profiles(service, api)))
        } catch (error: IllegalArgumentException) {
            throw SelectionFailure(selectionError(error.message.orEmpty()))
        }
        if (target == ScanModelSelection.PROFILE && id !in ids(models(service, api))) throw SelectionFailure(language(
            "Das ausgewählte Modell ist nicht mehr verfügbar. Bitte in den Einstellungen ein Modell auswählen.",
            "The selected model is no longer available. Choose a model in Settings."
        ))
        return route
    }

    private fun <T> selected(block: () -> T): T = try {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        block()
    } catch (error: Exception) {
        if (error is SelectionFailure || error is InterruptedException) throw error
        throw SelectionFailure(when (error) {
            is ServiceUnavailable -> error.message.orEmpty()
            is SecurityException -> selectionError("PROVIDER_ACCESS_DENIED")
            else -> language(
                "Das ausgewählte Modell ist nicht verfügbar. Bitte Service und Einstellungen prüfen und erneut versuchen.",
                "The selected model is unavailable. Check the service and Settings and try again."
            )
        }, error)
    }

    fun identify(imagePath: String, selection: ScanModelSelection): String {
        val image = File(imagePath)
        require(image.isFile && image.length() > 0L) { "Bilddatei fehlt." }
        return selected {
            withService { service ->
                val initial = generateWithImage(service, image, identifyPrompt(), selection)
                if (!needsAuthorRecovery(initial)) {
                    initial
                } else {
                    val recoveries = focusedAuthorRecoveries(service, image, selection)
                    if (recoveries.isEmpty()) initial else mergeAuthorRecoveries(initial, recoveries)
                }
            }
        }
    }

    fun enrich(prompt: String, selection: ScanModelSelection): String = selected {
        withService { service -> generateText(service, prompt, selection) }
    }

    internal fun generateText(
        service: ILlmService,
        prompt: String,
        selection: ScanModelSelection,
        timeoutSeconds: Long = TIMEOUT_SECONDS,
    ): String =
        selected {
            when (val route = validate(service, selection, image = false)) {
                ScanModelSelection.Route.Legacy ->
                    awaitResult(service, RequestKind.TEXT) { callback -> service.generate(prompt, callback) }
                is ScanModelSelection.Route.Agent ->
                    awaitStreaming(service, RequestKind.TEXT, timeoutSeconds) { requestId, callback ->
                        service.generateAgentStreaming(requestId, route.profileId, prompt, "[]", null, callback)
                    }
                is ScanModelSelection.Route.Explicit ->
                    awaitStreaming(service, RequestKind.TEXT, timeoutSeconds) { requestId, callback ->
                        service.generateStreaming(requestId, route.profileId, route.modelId, prompt, callback)
                    }
            }
        }

    internal fun generateWithImage(
        service: ILlmService, image: File, prompt: String, selection: ScanModelSelection,
        timeoutSeconds: Long = TIMEOUT_SECONDS,
    ): String =
        selected {
            val route = validate(service, selection, image = true)
            // LocalChat also sends a bounded, upright JPEG. Keep original bytes for local models.
            val payload = if (route is ScanModelSelection.Route.Explicit && route.profileId != ScanModelSelection.PROFILE)
                lanImage(image) else image
            try {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                ParcelFileDescriptor.open(payload, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                    when (route) {
                        is ScanModelSelection.Route.Agent -> throw SelectionFailure(selectionError("IMAGE_UNSUPPORTED"))
                        ScanModelSelection.Route.Legacy ->
                            awaitResult(service, RequestKind.IMAGE) { callback -> service.generateWithImage(prompt, descriptor, callback) }
                        is ScanModelSelection.Route.Explicit ->
                            awaitStreaming(service, RequestKind.IMAGE, timeoutSeconds) { requestId, callback ->
                                service.generateStreamingWithImage(requestId, route.profileId, route.modelId, prompt, descriptor, null, callback)
                            }
                    }
                }
            } finally {
                if (payload != image) payload.delete()
            }
        }

    @android.annotation.SuppressLint("ExifInterface")
    private fun lanImage(image: File): File {
        val maxEdge = 1536
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(image.path, options)
        val unreadable = language("Das Foto kann nicht gelesen werden. Bitte erneut aufnehmen.", "The photo cannot be read. Take another photo.")
        if (options.outWidth <= 0 || options.outHeight <= 0) throw SelectionFailure(unreadable)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > maxEdge * 2) options.inSampleSize *= 2
        val decoded = BitmapFactory.decodeFile(image.path, options) ?: throw SelectionFailure(unreadable)
        var upright: Bitmap? = null
        var jpeg: Bitmap? = null
        var file: File? = null
        try {
            val orientation = runCatching { ExifInterface(image.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }.getOrDefault(1)
            val transform = Matrix()
            val rotation = when (orientation) { 3, 4 -> 180f; 5, 6 -> 90f; 7, 8 -> 270f; else -> 0f }
            transform.setRotate(rotation)
            if (orientation in listOf(2, 4, 5, 7)) transform.postScale(-1f, 1f)
            val scale = minOf(1f, maxEdge.toFloat() / maxOf(decoded.width, decoded.height))
            transform.postScale(scale, scale)
            upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, transform, true)
            jpeg = Bitmap.createBitmap(upright.width, upright.height, Bitmap.Config.ARGB_8888)
            Canvas(jpeg).apply {
                drawColor(Color.WHITE)
                drawBitmap(upright, 0f, 0f, null)
            }
            file = File.createTempFile("book-lan-", ".jpg", checkNotNull(appContext).cacheDir)
            file.outputStream().use { check(jpeg.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
            ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                saveAttributes()
            }
            return file
        } catch (error: Exception) {
            file?.delete()
            throw error
        } finally {
            jpeg?.recycle()
            if (upright !== decoded) upright?.recycle()
            decoded.recycle()
        }
    }

    private fun focusedAuthorRecoveries(service: ILlmService, image: File, selection: ScanModelSelection): List<String> {
        fun recover(file: File, region: String): String? =
            runCatching { generateWithImage(service, file, authorRecoveryPrompt(region), selection) }
                .getOrElse { if (it is SelectionFailure || it is InterruptedException) throw it else null }
                ?.takeIf { it.isNotBlank() }

        val crops = createAuthorCrops(image)
        if (crops.isEmpty()) return listOfNotNull(recover(image, "gesamtes Cover"))
        return try {
            crops.mapNotNull { (region, file) -> recover(file, region) }
        } finally {
            crops.forEach { (_, file) -> file.delete() }
        }
    }

    private fun createAuthorCrops(image: File): List<Pair<String, File>> {
        val context = appContext ?: return emptyList()
        val bitmap = BitmapFactory.decodeFile(image.absolutePath) ?: return emptyList()
        return try {
            if (bitmap.width < 64 || bitmap.height < 64) return emptyList()
            val cropHeight = (bitmap.height * 0.45f).toInt().coerceIn(1, bitmap.height)
            val top = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, cropHeight)
            val bottomY = (bitmap.height - cropHeight).coerceAtLeast(0)
            val bottom = Bitmap.createBitmap(bitmap, 0, bottomY, bitmap.width, cropHeight)
            listOfNotNull(
                writeCrop(context.cacheDir, "author-top", top)?.let { "oberer Coverbereich" to it },
                writeCrop(context.cacheDir, "author-bottom", bottom)?.let { "unterer Coverbereich" to it },
            ).also {
                if (top !== bitmap) top.recycle()
                if (bottom !== bitmap) bottom.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun writeCrop(cacheDir: File, prefix: String, bitmap: Bitmap): File? = runCatching {
        val directory = File(cacheDir, "book-author-crops").apply { mkdirs() }
        val file = File(directory, "$prefix-${System.nanoTime()}.jpg")
        FileOutputStream(file).use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 96, output)) { "Autor-Crop konnte nicht gespeichert werden." }
        }
        require(file.length() > 0L) { "Autor-Crop ist leer." }
        file
    }.getOrNull()

    private fun needsAuthorRecovery(raw: String): Boolean {
        val parsed = parseObject(raw) ?: return false
        val author = parsed.optString("author", "").trim()
        val candidates = stringValues(parsed.optJSONArray("author_candidates"))
        val confidence = parsed.optDouble("confidence", 0.0).coerceIn(0.0, 1.0)
        return author.isBlank() ||
            candidates.size != 1 ||
            confidence < 0.98 ||
            looksLikeReviewAttribution(author)
    }

    private fun mergeAuthorRecoveries(initialRaw: String, recoveryRaws: List<String>): String {
        val initial = parseObject(initialRaw) ?: return initialRaw
        val recoveries = recoveryRaws.mapNotNull(::parseObject)
        if (recoveries.isEmpty()) return initialRaw

        val names = linkedSetOf<String>()
        recoveries.forEach { recovery ->
            val recoveredAuthor = recovery.optString("author", "").trim()
            if (recoveredAuthor.isNotBlank()) names += recoveredAuthor
            stringValues(recovery.optJSONArray("author_candidates")).forEach(names::add)
        }
        stringValues(initial.optJSONArray("author_candidates")).forEach(names::add)
        initial.optString("author", "").trim().takeIf { it.isNotBlank() }?.let(names::add)
        initial.put("author_candidates", JSONArray(names.toList()))

        val focusedAuthor = recoveries
            .asSequence()
            .map { it.optString("author", "").trim() }
            .firstOrNull { it.isNotBlank() && !looksLikeReviewAttribution(it) }
        if (!focusedAuthor.isNullOrBlank()) {
            initial.put("author", focusedAuthor)
            initial.put("confidence", recoveries.firstOrNull {
                it.optString("author", "").trim() == focusedAuthor
            }?.optDouble("confidence", initial.optDouble("confidence", 0.0)) ?: initial.optDouble("confidence", 0.0))
        }
        return initial.toString()
    }

    private fun parseObject(raw: String): JSONObject? = runCatching {
        val clean = raw
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val start = clean.indexOf('{')
        val end = clean.lastIndexOf('}')
        if (start < 0 || end <= start) return@runCatching null
        JSONObject(clean.substring(start, end + 1))
    }.getOrNull()

    private fun stringValues(values: JSONArray?): List<String> {
        if (values == null) return emptyList()
        val result = linkedSetOf<String>()
        for (i in 0 until values.length()) {
            values.optString(i).trim().takeIf { it.isNotBlank() }?.let(result::add)
        }
        return result.toList()
    }

    private fun looksLikeReviewAttribution(value: String): Boolean {
        val lower = value.lowercase(Locale.ROOT)
        if (',' in value) return true
        return listOf(
            "daily mail", "sunday times", "new york times", "financial times",
            "guardian", "telegraph", "independent", "washington post", "wall street journal",
            "magazine", "review", "zeitung", "press"
        ).any(lower::contains)
    }

    private class ServiceUnavailable(val code: String, message: String) : IllegalStateException(message)

    private fun <T> withService(block: (ILlmService) -> T): T {
        val context = checkNotNull(appContext) { "Android LLM Service context not initialized." }
        val latch = CountDownLatch(1)
        val serviceRef = AtomicReference<ILlmService?>()
        val errorRef = AtomicReference<Throwable?>()
        val worker = Thread.currentThread()
        val connectionLock = Any()
        var closed = false
        lateinit var connection: ServiceConnection
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                serviceRef.set(ILlmService.Stub.asInterface(binder))
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(connectionLock) {
                    if (closed) return
                    errorRef.set(ServiceUnavailable("SERVICE_ERROR", language("Android LLM Service wurde getrennt. Bitte erneut versuchen.", "Android LLM Service disconnected. Try again.")))
                    latch.countDown()
                    if (serviceRef.get() != null) worker.interrupt()
                }
            }
            override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)
            override fun onNullBinding(name: ComponentName?) {
                errorRef.set(ServiceUnavailable("SERVICE_ERROR", "Android LLM Service returned null binding."))
                latch.countDown()
            }
        }
        val intent = Intent("de.fgna.androidllmservice.BIND").apply {
            component = ComponentName("de.fgna.androidllmservice", "de.fgna.androidllmservice.LlmBinderService")
        }
        if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
            throw ServiceUnavailable("NO_SERVICE", language(
                "Android LLM Service ist nicht installiert oder nicht verfügbar.",
                "Android LLM Service is not installed or unavailable."
            ))
        }
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw ServiceUnavailable("TIMEOUT", language(
                "Zeitüberschreitung beim Verbinden mit Android LLM Service. Bitte erneut versuchen.",
                "Connecting to Android LLM Service timed out. Try again."
            ))
            errorRef.get()?.let { throw it }
            val service = checkNotNull(serviceRef.get()) {
                "Android LLM Service konnte nicht verbunden werden."
            }
            val result = block(service)
            errorRef.get()?.let { throw it }
            return result
        } catch (error: InterruptedException) {
            throw (errorRef.get() ?: error)
        } finally {
            synchronized(connectionLock) { closed = true }
            runCatching { context.unbindService(connection) }
            errorRef.get()?.let {
                Thread.interrupted()
                throw it
            }
        }
    }

    private fun awaitResult(service: ILlmService, kind: RequestKind, start: (ILlmCallback) -> Unit): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>()
        val settled = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>()
        val binder = service.asBinder()
        val death = IBinder.DeathRecipient {
            if (!settled.compareAndSet(false, true)) return@DeathRecipient
            error.set(SelectionFailure(language(
                "Android LLM Service wurde beendet. Bitte erneut versuchen.",
                "Android LLM Service stopped. Try again."
            )))
            latch.countDown()
        }
        binder.linkToDeath(death, 0)
        try {
            start(object : ILlmCallback.Stub() {
                override fun onSuccess(text: String?, initializationMillis: Long, generationMillis: Long, coldStart: Boolean) {
                    if (!settled.compareAndSet(false, true)) return
                    result.set(text.orEmpty())
                    latch.countDown()
                }

                override fun onError(code: String?, message: String?) {
                    if (!settled.compareAndSet(false, true)) return
                    error.set(SelectionFailure(serviceErrorMessage(kind, code, message)))
                    latch.countDown()
                }
            })
            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) throw SelectionFailure(language(
                "Zeitüberschreitung bei der Inferenz. Bitte erneut versuchen.",
                "Inference timed out. Try again."
            ))
            error.get()?.let { throw it }
            return result.get().orEmpty().trim().also {
                if (it.isBlank()) throw SelectionFailure(language(
                    "Das Modell hat ein leeres Ergebnis geliefert. Bitte erneut versuchen.",
                    "The model returned an empty result. Try again."
                ))
            }
        } finally {
            settled.set(true)
            runCatching { binder.unlinkToDeath(death, 0) }
        }
    }

    private fun awaitStreaming(
        service: ILlmService,
        kind: RequestKind,
        timeoutSeconds: Long = TIMEOUT_SECONDS,
        start: (String, ILlmStreamCallback) -> Unit,
    ): String {
        val requestId = UUID.randomUUID().toString()
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>()
        val settled = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>()
        val binder = service.asBinder()
        val death = IBinder.DeathRecipient {
            if (!settled.compareAndSet(false, true)) return@DeathRecipient
            failure.set(SelectionFailure(language(
                "Android LLM Service wurde beendet. Bitte erneut versuchen.",
                "Android LLM Service stopped. Try again."
            )))
            latch.countDown()
        }
        binder.linkToDeath(death, 0)
        var completed = false
        try {
            start(requestId, object : ILlmStreamCallback.Stub() {
                override fun onToken(delta: String?) = Unit
                override fun onSuccess(text: String?, initializationMillis: Long, generationMillis: Long,
                                       coldStart: Boolean, providerId: String?, modelName: String?) {
                    if (!settled.compareAndSet(false, true)) return
                    result.set(text.orEmpty())
                    latch.countDown()
                }
                override fun onError(code: String?, message: String?) {
                    if (!settled.compareAndSet(false, true)) return
                    failure.set(SelectionFailure(serviceErrorMessage(kind, code, message)))
                    latch.countDown()
                }
            })
            if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)) throw SelectionFailure(language(
                "Zeitüberschreitung bei der Inferenz. Bitte Android LLM Service prüfen und erneut versuchen.",
                "Inference timed out. Check Android LLM Service and try again."
            ))
            completed = true
            failure.get()?.let { throw it }
            return result.get().orEmpty().trim().also {
                if (it.isBlank()) throw SelectionFailure(language(
                    "Das Modell hat ein leeres Ergebnis geliefert. Bitte erneut versuchen.",
                    "The model returned an empty result. Try again."
                ))
            }
        } finally {
            settled.set(true)
            if (!completed) runCatching { service.cancelRequest(requestId) }
            runCatching { binder.unlinkToDeath(death, 0) }
        }
    }

    private fun serviceErrorMessage(kind: RequestKind, code: String?, message: String?): String {
        // Match only the service's known diagnostic formats, never display arbitrary server text.
        val http = Regex("LAN provider returned HTTP ([1-5][0-9]{2}) after [0-9]{1,12} ms")
            .matchEntire(message.orEmpty())?.groupValues?.get(1)
        val network = Regex("Phase: (connect/TLS|request upload|response headers|response body); HTTP: (none|[1-5][0-9]{2}); Error: ([A-Za-z]+Exception); Elapsed: [0-9]{1,12} ms")
            .matchEntire(message.orEmpty())?.groupValues?.get(3)
        val cleanCode = code.orEmpty().trim().uppercase(Locale.ROOT)
        if (http != null && cleanCode in setOf("GENERATION_FAILURE", "MODEL_CAPABILITY_MISMATCH")) return when (http) {
            "401", "403" -> language(
                "Server-Authentifizierung fehlgeschlagen (HTTP $http). Bitte Zugangsdaten in Android LLM Service prüfen.",
                "Server authentication failed (HTTP $http). Check credentials in Android LLM Service.")
            else -> language(
                "Server hat die Anfrage abgelehnt (HTTP $http). Bitte Serverkonfiguration in Android LLM Service prüfen.",
                "Server rejected the request (HTTP $http). Check the server configuration in Android LLM Service.")
        }
        return when (cleanCode) {
            "UNKNOWN_PROVIDER", "PROVIDER_ACCESS_DENIED", "PERMISSION_DENIED", "ACCESS_DENIED" -> selectionError("PROVIDER_ACCESS_DENIED")
            "TIMEOUT", "INFERENCE_TIMEOUT", "REQUEST_TIMEOUT" -> language(
                "Zeitüberschreitung bei der Inferenz. Bitte Verbindung und Android LLM Service prüfen und erneut versuchen.",
                "Inference timed out. Check your connection and Android LLM Service and try again.")
            "NETWORK_FAILURE" -> when (network) {
                "SSLHandshakeException", "SSLPeerUnverifiedException", "SSLException" -> language(
                    "TLS-Verbindung fehlgeschlagen. Bitte Zertifikat und Vertrauen in Android LLM Service prüfen.",
                    "TLS connection failed. Check the certificate and trust settings in Android LLM Service.")
                "SocketTimeoutException" -> language(
                    "Zeitüberschreitung beim Serverzugriff. Bitte Verbindung und Android LLM Service prüfen.",
                    "Server request timed out. Check your connection and Android LLM Service.")
                else -> language("Server nicht erreichbar. Bitte Verbindung und Android LLM Service prüfen.", "Server unavailable. Check your connection and Android LLM Service.")
            }
            "UNKNOWN_MODEL" -> language(
                "Das ausgewählte Modell ist nicht verfügbar. Bitte in den Einstellungen ein Modell auswählen.",
                "The selected model is unavailable. Choose a model in Settings."
            )
            "PROVIDER_NOT_READY" -> language(
                "Das ausgewählte Modell ist nicht bereit. Bitte Android LLM Service prüfen und erneut versuchen.",
                "The selected model is not ready. Check Android LLM Service and try again."
            )
            "MODEL_CAPABILITY_MISMATCH" -> if (kind == RequestKind.IMAGE) selectionError("IMAGE_UNSUPPORTED") else language(
                "Textinferenz fehlgeschlagen. Bitte Android LLM Service prüfen.",
                "Text inference failed. Check Android LLM Service."
            )
            "GENERATION_FAILURE" -> when {
                message == "The model kept thinking without an answer." -> language(
                    "Das Modell hat ohne Antwort weitergedacht. Bitte Thinking für dieses Profil in Android LLM Service ausschalten und erneut versuchen.",
                    "The model kept thinking without an answer. Turn off thinking for this profile in Android LLM Service and retry.")
                message == "LAN provider sent an unreadable stream." -> language(
                    "Server hat einen unlesbaren Antwortstrom geliefert. Bitte Android LLM Service und Server prüfen.",
                    "The server returned an unreadable response stream. Check Android LLM Service and the server.")
                else -> language(
                    "Generierung fehlgeschlagen. Bitte Android LLM Service und das ausgewählte Modell prüfen und erneut versuchen.",
                    "Generation failed. Check Android LLM Service and the selected model and try again.")
            }
            "TRANSPORT_AUTH_REQUIRED" -> language(
                "Server-Authentifizierung fehlgeschlagen. Bitte Zugangsdaten in Android LLM Service prüfen.",
                "Server authentication failed. Check credentials in Android LLM Service.")
            "NOT_ENOUGH_MEMORY" -> language(
                "Nicht genügend Speicher. Bitte ein kleineres Modell auswählen.",
                "Not enough memory. Choose a smaller model."
            )
            "MODEL_NOT_READY" ->
                "Im Android LLM Service ist kein Modell bereit. Bitte dort zuerst ein Modell auswählen oder importieren."
            "INVALID_REQUEST" -> if (message == "Image exceeds the size limit.") language(
                "Das Foto überschreitet die Größenbegrenzung des Service. Bitte ein kleineres Foto verwenden.",
                "The photo exceeds the service size limit. Use a smaller photo.") else language(
                "Ungültige Anfrage. Bitte Android LLM Service aktualisieren und erneut versuchen.",
                "Invalid request. Update Android LLM Service and try again.")
            else -> language(
                "Inferenz fehlgeschlagen. Bitte Android LLM Service und das ausgewählte Modell prüfen und erneut versuchen.",
                "Inference failed. Check Android LLM Service and the selected model and try again.")
        }
    }

    private fun identifyPrompt(): String = """
        Du liest ein Foto eines einzelnen physischen Buches oder Buchrückens.
        Arbeite wie OCR: Extrahiere ausschließlich Text und Personennamen, die auf dem Foto wirklich sichtbar sind.
        Erfinde keine Namen oder Metadaten und ergänze insbesondere keinen Autor aus deinem Weltwissen.

        Antworte ausschließlich mit genau einem JSON-Objekt ohne Markdown:
        {
          "title": "sichtbarer Buchtitel in normaler Schreibweise",
          "author": "plausibelster sichtbarer Autor oder leerer String",
          "author_candidates": ["alle auf dem Buch lesbaren Personennamen"],
          "language": "Sprache der fotografierten konkreten Ausgabe oder leerer String",
          "confidence": 0.0
        }

        Regeln:
        - Lies zuerst systematisch alle Textbereiche des Buches: oberen Rand, Autorenzeile über dem Titel, Titel, Untertitel sowie Zitat-/Rezensionszeilen unten.
        - Führe vor der Antwort einen zweiten visuellen Kontrollblick unmittelbar oberhalb, unterhalb und neben dem Haupttitel durch. Kleine Autorenzeilen dürfen nicht von größeren Zitat- oder Rezensionsnamen verdrängt werden.
        - title muss der eigentliche Buchtitel sein, nicht Verlag, Werbespruch, Zitat, Reihenlogo oder Unterzeile einer Rezension.
        - Gib title in üblicher Schreibweise zurück. Übernimm reine GROSSSCHREIBUNG des Covers nicht, wenn normale Groß-/Kleinschreibung eindeutig ist.
        - author_candidates enthält ALLE tatsächlich lesbaren Personennamen auf dem Buch, unabhängig davon, ob sie Autor, Rezensent oder zitierte Person sind. Die Liste ist eine reine Sichtbarkeitsliste.
        - Kopiere Namen buchstabengetreu vom Foto. Erfinde oder vervollständige keine Namen. Ein Name, der nicht sichtbar ist, darf niemals in author_candidates oder author stehen.
        - Bevorzuge für author einen Namen, der typografisch als Autorenzeile direkt oberhalb oder nahe beim Titel steht.
        - Namen aus Rezensionen, Zitaten, Presseangaben oder Empfehlungen dürfen in author_candidates stehen, aber NICHT als author gewählt werden. Warnsignale sind Anführungszeichen sowie Zusätze wie Zeitung, Magazin, Daily Mail, Sunday Times, New York Times o. Ä.
        - Wenn mehrere Namen sichtbar sind und ihre Rolle unklar ist, setze author auf den plausibelsten sichtbaren Kandidaten oder leer; erfinde niemals eine weitere Alternative.
        - language bezeichnet die Sprache dieser fotografierten Ausgabe. Nutze dafür ALLE sichtbaren sprachlichen Hinweise auf dem Cover oder Buchrücken, insbesondere Untertitel, Klappentext-Fragmente, Reihen-/Verlagszusätze und sonstige lesbare Wörter; ein Eigenname oder sprachneutraler Titel allein reicht nicht.
        - Wenn die Sprache der konkreten Ausgabe anhand des sichtbaren Texts nicht belastbar bestimmbar ist, setze language auf einen leeren String. Rate nicht anhand von Autor, Originalwerk oder Weltwissen.
        - confidence liegt zwischen 0 und 1 und bewertet gemeinsam die Sicherheit von Titel und author. Bei unklarem Autor muss confidence deutlich sinken.
        - Wenn kein Titel sicher lesbar ist, setze title auf einen leeren String.
    """.trimIndent()

    private fun authorRecoveryPrompt(region: String): String = """
        Dies ist ein fokussierter visueller OCR-Kontrolllauf auf dem $region eines physischen Buchcovers.
        Der Ausschnitt wurde absichtlich vergrößert, damit kleine Namen lesbar werden.
        Ignoriere vollständig dein Weltwissen darüber, wer ein bestimmtes Buch geschrieben hat.
        Verwende ausschließlich Buchstaben und typografische Rollen, die du in DIESEM Ausschnitt tatsächlich sehen kannst.

        Antworte ausschließlich mit genau einem JSON-Objekt ohne Markdown:
        {
          "author": "sichtbarer Name aus einer eigentlichen Autorenzeile oder leerer String",
          "author_candidates": ["alle tatsächlich sichtbaren Personennamen in diesem Ausschnitt"],
          "confidence": 0.0
        }

        Regeln:
        - Suche systematisch nach einer eigenständigen Autorenzeile, besonders an Außenrändern sowie oberhalb oder unterhalb des Titels.
        - Ein Name in oder neben einem Zitat, in Anführungszeichen oder zusammen mit einer Zeitung/Magazin/Pressequelle ist ein Rezensent oder Empfehlungsgeber und darf nicht als author gewählt werden.
        - Kurze Lobzeilen oder Rezensionen sind keine Autorenzeilen, auch wenn der Personenname typografisch auffällig ist.
        - author muss buchstabengetreu in diesem Ausschnitt sichtbar sein. Erfinde, korrigiere oder vervollständige keinen Namen aus Wissen über das Buch.
        - author_candidates ist nur eine Liste sichtbarer Namen; dort dürfen auch Rezensenten stehen.
        - Wenn keine eigentliche Autorenzeile sicher erkennbar ist, setze author auf einen leeren String.
        - confidence bewertet nur die visuelle Sicherheit der Autorenzuordnung in diesem Ausschnitt.
    """.trimIndent()
}
