package de.fgna.library

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.Binder
import de.fgna.androidllmservice.ILlmCallback
import de.fgna.androidllmservice.ILlmService
import de.fgna.androidllmservice.ILlmStreamCallback
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScanInferenceTest {
    private class Service {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val calls = mutableListOf<String>()
        var callback: ILlmStreamCallback? = null
        var legacy: ILlmCallback? = null
        var legacyBytes: ByteArray? = null
        var expectedProfile = "server"
        var requestId = ""
        var cancelledId = ""
        var profiles = """[{"id":"server","ready":true,"supportsText":true,"supportsImage":true,"thinking":true}]"""
        var inspectImage: ((Array<out Any?>) -> Unit)? = null
        private val binder = Binder()
        val api = Proxy.newProxyInstance(ILlmService::class.java.classLoader, arrayOf(ILlmService::class.java)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "getApiVersion" -> 6
                "isModelReady" -> true
                "getModelsJson" -> """[{"id":"local"}]"""
                "getProviderProfilesJson" -> profiles
                "generateStreamingWithImage", "generateStreaming" -> {
                    calls += method.name
                    requestId = args!![0] as String
                    assertEquals(expectedProfile, args[1])
                    if (method.name == "generateStreamingWithImage") inspectImage?.invoke(args)
                    callback = args.last() as ILlmStreamCallback
                    started.countDown()
                    null
                }
                "generateWithImage" -> {
                    calls += method.name
                    legacy = args!!.last() as ILlmCallback
                    legacyBytes = ParcelFileDescriptor.AutoCloseInputStream(
                        ParcelFileDescriptor.dup((args[1] as ParcelFileDescriptor).fileDescriptor)
                    ).use { it.readBytes() }
                    started.countDown()
                    null
                }
                "cancelRequest" -> {
                    cancelledId = args!![0] as String
                    cancelled.countDown()
                    true
                }
                else -> throw AssertionError(method.name)
            }
        } as ILlmService
    }

    @Before fun install() { LocalBookInference.install(RuntimeEnvironment.getApplication()) }

    private fun withImage(block: (File) -> Unit) {
        val file = File.createTempFile("synthetic-cover", ".jpg", RuntimeEnvironment.getApplication().cacheDir)
        try {
            val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.RED)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            bitmap.recycle()
            block(file)
        } finally { file.delete() }
    }

    @Test fun lanImageUsesSelectedProfileBoundedJpegAndOwnerThinkingSetting() = withImage { image ->
        val bitmap = Bitmap.createBitmap(2400, 3200, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        // Trailing bytes are legal for a decoded image, but exceed the service's LAN payload limit.
        image.appendBytes(ByteArray(8 * 1024 * 1024))
        val originalSize = image.length()
        val service = Service()
        service.inspectImage = { args ->
            assertEquals("", args[2]) // LAN model belongs to the service, never a stale local ID.
            assertEquals("fixture", args[3])
            assertNull(args[5]) // Keep the owner's thinking setting, as in LocalChat.
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(
                ParcelFileDescriptor.dup((args[4] as ParcelFileDescriptor).fileDescriptor)
            ).use { it.readBytes() }
            assertTrue(bytes.size < 8 * 1024 * 1024)
            assertEquals(0xff, bytes[0].toInt() and 0xff)
            assertEquals(0xd8, bytes[1].toInt() and 0xff)
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(1152, decoded.width)
            assertEquals(1536, decoded.height)
            assertTrue(Color.red(decoded.getPixel(500, 500)) > 240)
            decoded.recycle()
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<String> {
                LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(id = "stale-local", profileId = "server"))
            }
            if (!service.started.await(5, TimeUnit.SECONDS)) result.get(1, TimeUnit.SECONDS)
            assertEquals(0L, service.started.count)
            service.callback!!.onToken("incomplete JSON")
            service.callback!!.onSuccess("{\"title\":\"Synthetic\"}", 0, 0, false, "server", "fixture")
            assertEquals("Synthetic", org.json.JSONObject(result.get(5, TimeUnit.SECONDS)).getString("title"))
            assertEquals(originalSize, image.length())
            assertEquals(listOf("generateStreamingWithImage"), service.calls)
        } finally { executor.shutdownNow() }
    }

    @Test fun lanImageAppliesExifRotationAndRemovesMetadata() = withImage { image ->
        android.media.ExifInterface(image.path).apply {
            setAttribute(android.media.ExifInterface.TAG_ORIENTATION, "6")
            setAttribute(android.media.ExifInterface.TAG_IMAGE_DESCRIPTION, "synthetic-only")
            saveAttributes()
        }
        val service = Service()
        service.inspectImage = { args ->
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(
                ParcelFileDescriptor.dup((args[4] as ParcelFileDescriptor).fileDescriptor)
            ).use { it.readBytes() }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(48, decoded.width)
            assertEquals(32, decoded.height)
            decoded.recycle()
            val exif = android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
            assertNull(exif.getAttribute(android.media.ExifInterface.TAG_IMAGE_DESCRIPTION))
            assertEquals(1, exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1))
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<String> {
                LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"))
            }
            if (!service.started.await(5, TimeUnit.SECONDS)) result.get(1, TimeUnit.SECONDS)
            service.callback!!.onSuccess("synthetic", 0, 0, false, "server", "fixture")
            assertEquals("synthetic", result.get(5, TimeUnit.SECONDS))
            assertTrue(image.parentFile!!.listFiles()!!.none { it.name.startsWith("book-lan-") })
        } finally { executor.shutdownNow() }
    }

    @Test fun explicitlySelectedLocalModelKeepsOriginalImageBytes() = withImage { image ->
        val original = image.readBytes()
        val service = Service().apply { expectedProfile = "on-device" }
        service.inspectImage = { args ->
            assertEquals("local", args[2])
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(
                ParcelFileDescriptor.dup((args[4] as ParcelFileDescriptor).fileDescriptor)
            ).use { it.readBytes() }
            assertArrayEquals(original, bytes)
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<String> {
                LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(id = "local"))
            }
            if (!service.started.await(5, TimeUnit.SECONDS)) result.get(1, TimeUnit.SECONDS)
            service.callback!!.onSuccess("local", 0, 0, false, "on-device", "fixture")
            assertEquals("local", result.get(5, TimeUnit.SECONDS))
            assertEquals(listOf("generateStreamingWithImage"), service.calls)
        } finally { executor.shutdownNow() }
    }

    @Test fun unreadableLanPhotoFailsBeforeRequestWithoutFallback() = withImage { image ->
        image.writeText("not an image")
        val service = Service()
        val error = assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"))
        }
        assertTrue(error.message.orEmpty().contains("photo cannot be read"))
        assertTrue(service.calls.isEmpty())
    }

    private fun imageFailure(code: String, message: String): String {
        var failure = ""
        withImage { image ->
            val service = Service()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<String> {
                    LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"))
                }
                assertTrue(service.started.await(5, TimeUnit.SECONDS))
                service.callback!!.onError(code, message)
                failure = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                    result.get(5, TimeUnit.SECONDS)
                }.cause!!.message.orEmpty()
                assertEquals(listOf("generateStreamingWithImage"), service.calls)
            } finally { executor.shutdownNow() }
        }
        return failure
    }

    @Test fun safeServiceDiagnosticsDistinguishHttpTlsTimeoutAndModelOutput() {
        val cases = listOf(
            Triple("GENERATION_FAILURE", "LAN provider returned HTTP 422 after 12 ms", "HTTP 422"),
            Triple("MODEL_CAPABILITY_MISMATCH", "LAN provider returned HTTP 422 after 12 ms", "HTTP 422"),
            Triple("TRANSPORT_AUTH_REQUIRED", "private", "authentication"),
            Triple("PROVIDER_ACCESS_DENIED", "private", "Authorize Personal Library"),
            Triple("GENERATION_FAILURE", "LAN provider returned HTTP 401 after 12 ms", "authentication"),
            Triple("NETWORK_FAILURE", "Phase: connect/TLS; HTTP: none; Error: SSLHandshakeException; Elapsed: 12 ms", "TLS"),
            Triple("NETWORK_FAILURE", "Phase: response headers; HTTP: none; Error: SocketTimeoutException; Elapsed: 12 ms", "timed out"),
            Triple("GENERATION_FAILURE", "The model kept thinking without an answer.", "thinking"),
            Triple("GENERATION_FAILURE", "LAN provider sent an unreadable stream.", "unreadable"),
            Triple("INVALID_REQUEST", "Image exceeds the size limit.", "size limit")
        )
        for ((code, message, expected) in cases) {
            val result = imageFailure(code, message)
            assertTrue("Expected $expected in $result", result.contains(expected))
            assertFalse(result.contains("image-capable"))
        }
        assertTrue(imageFailure("MODEL_CAPABILITY_MISMATCH", "private").contains("image-capable"))
        assertFalse(imageFailure("GENERATION_FAILURE", "private").contains("image-capable"))
    }

    @Test fun serviceDiagnosticsNeverEchoUnrecognizedOrInjectedDetails() {
        for (message in listOf(
            "private https://private.invalid/?token=secret",
            "LAN provider returned HTTP 422 after 12 ms; secret",
            "secret Phase: connect/TLS; HTTP: none; Error: SSLHandshakeException; Elapsed: 12 ms",
            "Phase: secret; HTTP: 500; Error: secret; Elapsed: 12 ms",
            "The model kept thinking without an answer. secret"
        )) for (code in listOf("NETWORK_FAILURE", "GENERATION_FAILURE", "INVALID_REQUEST")) {
            val result = imageFailure(code, message)
            assertFalse(result.contains("secret"))
            assertFalse(result.contains("private"))
            assertFalse(result.contains("HTTP 422"))
        }
    }

    @Test fun undiscoveredOrUnauthorizedLanProfileNeverSendsAnImageOrFallsBack() = withImage { image ->
        val service = Service().apply { profiles = "[]" }
        assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"))
        }
        assertTrue(service.calls.isEmpty())
    }

    @Test fun imageTimeoutCancelsSameRequestAndDeletesOnlyTemporaryPayload() = withImage { image ->
        val service = Service()
        assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"), timeoutSeconds = 0)
        }
        assertEquals(service.requestId, service.cancelledId)
        assertTrue(image.isFile)
        assertTrue(image.parentFile!!.listFiles()!!.none { it.name.startsWith("book-lan-") })
        assertEquals(listOf("generateStreamingWithImage"), service.calls)
    }

    @Test fun delayedServerResultWaitsForTerminalCallback() = withImage { image ->
        val service = Service()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<String> {
                LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"))
            }
            assertTrue(service.started.await(5, TimeUnit.SECONDS))
            service.callback!!.onToken("partial")
            assertFalse(result.isDone)
            service.callback!!.onSuccess("complete", 0, 0, false, "server", "fixture")
            assertEquals("complete", result.get(5, TimeUnit.SECONDS))
            assertEquals(listOf("generateStreamingWithImage"), service.calls)
        } finally { executor.shutdownNow() }
    }

    @Test fun cancellationCancelsExactServerRequestAndIgnoresLateSuccess() = withImage { image ->
        val service = Service()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<String> {
                LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"))
            }
            assertTrue(service.started.await(5, TimeUnit.SECONDS))
            result.cancel(true)
            assertTrue(service.cancelled.await(5, TimeUnit.SECONDS))
            assertEquals(service.requestId, service.cancelledId)
            service.callback!!.onSuccess("late", 0, 0, false, "server", "fixture")
            assertTrue(result.isCancelled)
            executor.shutdown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(image.isFile)
            assertTrue(image.parentFile!!.listFiles()!!.none { it.name.startsWith("book-lan-") })
            assertEquals(1, service.calls.size)
        } finally { executor.shutdownNow() }
    }

    @Test fun timeoutCancelsWithoutFallbackAndUsesRouteNeutralWording() {
        val service = Service()
        val error = assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateText(service.api, "fixture", ScanModelSelection(profileId = "server"), timeoutSeconds = 0)
        }
        assertFalse(error.message.orEmpty().contains("local", ignoreCase = true))
        assertEquals(service.requestId, service.cancelledId)
        assertEquals(listOf("generateStreaming"), service.calls)
    }

    @Test fun terminalServerErrorsAreActionableAndNeverEchoPrivateServiceDetails() = withImage { image ->
        for (code in listOf("NETWORK_FAILURE", "PROVIDER_ACCESS_DENIED", "MODEL_CAPABILITY_MISMATCH", "INFERENCE_FAILED", "INVALID_REQUEST", "unknown-private-code")) {
            val service = Service()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<String> {
                    LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"))
                }
                assertTrue(service.started.await(5, TimeUnit.SECONDS))
                service.callback!!.onError(code, "credential=secret; private title; photo contents")
                val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }.cause!!
                assertTrue(error is LocalBookInference.SelectionFailure)
                assertFalse(error.message.orEmpty().contains("secret"))
                assertFalse(error.message.orEmpty().contains("private"))
                assertTrue(error.message.orEmpty().isNotBlank())
                assertEquals(1, service.calls.size)
            } finally { executor.shutdownNow() }
        }
    }

    @Test fun emptyResponseIsTerminalAndFirstCallbackWins() = withImage { image ->
        val service = Service()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<String> {
                LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection(profileId = "server"))
            }
            assertTrue(service.started.await(5, TimeUnit.SECONDS))
            service.callback!!.onSuccess("  ", 0, 0, false, "server", "fixture")
            service.callback!!.onSuccess("late replacement", 0, 0, false, "server", "fixture")
            assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }
        } finally { executor.shutdownNow() }
    }

    @Test fun legacyLocalScanningStillCompletes() = withImage { image ->
        val service = Service()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<String> {
                LocalBookInference.generateWithImage(service.api, image, "fixture", ScanModelSelection())
            }
            assertTrue(service.started.await(5, TimeUnit.SECONDS))
            service.legacy!!.onSuccess("local result", 0, 0, false)
            assertEquals("local result", result.get(5, TimeUnit.SECONDS))
            assertArrayEquals(image.readBytes(), service.legacyBytes)
            assertEquals(listOf("generateWithImage"), service.calls)
        } finally { executor.shutdownNow() }
    }
}
