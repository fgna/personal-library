package de.fgna.library

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.webkit.WebView
import de.fgna.androidllmservice.ILlmService
import de.fgna.androidllmservice.ILlmStreamCallback
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class MainScanLifecycleTest {
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var activity: MainActivity
    private lateinit var bridge: MainActivity.BookSourceBridge
    private lateinit var web: WebView
    private val callbacks = CopyOnWriteArrayList<ILlmStreamCallback>()
    private val binder = Binder()
    private var textResponse = """{"summary":"Localized fixture","main_idea":"Fixture idea","genres":[]}"""
    private val component = ComponentName("de.fgna.androidllmservice", "de.fgna.androidllmservice.LlmBinderService")
    private val service = Proxy.newProxyInstance(ILlmService::class.java.classLoader, arrayOf(ILlmService::class.java)) { _, method, args ->
        when (method.name) {
            "asBinder" -> binder
            "getApiVersion" -> 6
            "getProviderProfilesJson" -> """[{"id":"server","ready":true,"supportsText":true,"supportsImage":true}]"""
            "generateStreamingWithImage" -> {
                assertEquals("server", args!![1])
                assertEquals("", args[2])
                val callback = args.last() as ILlmStreamCallback
                callbacks += callback
                // Focused author recovery uses the same selected route and needs no network fixture.
                if (callbacks.size > 1) callback.onSuccess("""{"title":"Synthetic","author":"","author_candidates":[],"confidence":0}""", 0, 0, false, "server", "fixture")
                null
            }
            "generateStreaming" -> {
                assertEquals("server", args!![1])
                (args.last() as ILlmStreamCallback).onSuccess(textResponse, 0, 0, false, "server", "fixture")
                null
            }
            "cancelRequest" -> true
            else -> throw AssertionError(method.name)
        }
    } as ILlmService

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        LocalBookInference.install(app)
        app.getSharedPreferences("library", 0).edit().putString(ScanModelSelection.PROFILE_KEY, "server").commit()
        File(app.filesDir, "books-cache.json").writeText("""{"books":[]}""")
        binder.attachInterface(service, "de.fgna.androidllmservice.ILlmService")
        shadowOf(app).setComponentNameAndServiceForBindService(component, binder)
        create()
    }

    private fun create(state: Bundle? = null) {
        controller = Robolectric.buildActivity(MainActivity::class.java).create(state).start().resume()
        activity = controller.get()
        bridge = activity.BookSourceBridge()
        web = activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as WebView
    }

    @After fun destroy() { controller.pause().stop().destroy() }

    private fun script() = shadowOf(web).lastEvaluatedJavascript.orEmpty()
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Timed out waiting for scan; last UI script: ${script()}", condition())
    }

    private fun capture(): File {
        bridge.captureBook()
        val request = shadowOf(activity).nextStartedActivityForResult
        val file = File(request.intent.getStringExtra(BookCameraActivity.EXTRA_OUTPUT_PATH)!!)
        val bitmap = android.graphics.Bitmap.createBitmap(64, 96, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.RED)
        file.outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
        shadowOf(activity).receiveResult(request.intent, Activity.RESULT_OK, Intent())
        await { callbacks.isNotEmpty() }
        return file
    }

    @Test fun delayedServerFailurePersistsRetainsPhotoAndRetryUsesSameSelection() {
        val file = capture()
        assertTrue(script().contains("recognizing"))
        bridge.captureBook()
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        callbacks[0].onError("NETWORK_FAILURE", "secret credential and private image content")
        await { script().contains("Server unavailable") }
        assertFalse(script().contains("secret"))
        assertTrue(script().contains(", 1, true)"))
        assertTrue(file.isFile)
        assertFalse(File(activity.filesDir, "books-cache.json").readText().contains("title"))
        activity.getSharedPreferences("library", 0).edit().putString(ScanModelSelection.PROFILE_KEY, "other").commit()
        bridge.retryBookScan()
        await { script().contains("__bookIdentityResult") }
        assertEquals(4, callbacks.size) // Failed request, retry, and two focused author crops.
        assertTrue(file.isFile)
    }

    @Test fun cancellationAndLateCallbacksCannotOverwriteNewScanOrSave() {
        capture()
        bridge.cancelBookScan()
        assertTrue(script().contains("cancelled"))
        callbacks[0].onSuccess("""{"title":"Late","author":""}""", 0, 0, false, "server", "fixture")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(script().contains("cancelled"))
        assertFalse(org.json.JSONObject(bridge.addRecognizedBook("Late", "", false)).getBoolean("ok"))
        bridge.captureBook()
        val opening = script()
        callbacks[0].onError("NETWORK_FAILURE", "late failure")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(opening, script())
        assertNotNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test fun successfulRecognitionAndConfirmedMetadataDoNotWriteUntilReviewConfirmation() {
        capture()
        callbacks[0].onSuccess("""{"title":"Synthetic","author":"","author_candidates":[],"confidence":1}""", 0, 0, false, "server", "fixture")
        await { script().contains("__bookIdentityResult") }
        bridge.enrichBookMetadata("Synthetic", "")
        await { script().contains("__bookMetadataResult") }
        assertEquals("""{"books":[]}""", File(activity.filesDir, "books-cache.json").readText())
        assertTrue(org.json.JSONObject(bridge.addRecognizedBook("Synthetic", "", false)).getBoolean("ok"))
        assertEquals("Synthetic", org.json.JSONObject(File(activity.filesDir, "books-cache.json").readText()).getJSONArray("books").getJSONObject(0).getString("title"))
    }

    @Test fun finishingDuplicateMergeDeletesPhotoAndPreventsReviewReplayAfterReload() {
        val file = capture()
        callbacks[0].onSuccess("""{"title":"Synthetic","author":"","author_candidates":[],"confidence":1}""", 0, 0, false, "server", "fixture")
        await { script().contains("__bookIdentityResult") }
        bridge.enrichBookMetadata("Synthetic", "")
        await { script().contains("__bookMetadataResult") }
        val catalog = File(activity.filesDir, "books-cache.json")
        catalog.writeText("""{"books":[{"title":"Synthetic","author":"","summary":""}]}""")
        assertTrue(org.json.JSONObject(bridge.addRecognizedBook("Synthetic", "", false)).getBoolean("duplicate"))
        assertTrue(file.isFile)
        assertTrue(org.json.JSONObject(bridge.updateBookEntry(0,
            """{"title":"Synthetic","author":"","summary":"Merged fixture"}""")).getBoolean("ok"))

        // The successful merge handler finishes the scan before requesting the page reload.
        bridge.cancelBookScan()
        bridge.reloadLibrary()
        val afterCompletion = script()
        assertFalse(file.exists())
        web.webViewClient.onPageFinished(web, "https://appassets.androidplatform.net/assets/www/mobile.html")
        assertEquals(afterCompletion, script())
        assertFalse(script().contains("__bookMetadataResult"))
        assertFalse(org.json.JSONObject(bridge.addRecognizedBook("Synthetic", "", true)).getBoolean("ok"))
        val state = Bundle()
        controller.saveInstanceState(state)
        assertNull(state.getString("scan_photo"))
        assertFalse(state.getBoolean("scan_interrupted"))
        val books = org.json.JSONObject(catalog.readText()).getJSONArray("books")
        assertEquals(1, books.length())
        assertEquals("Merged fixture", books.getJSONObject(0).getString("summary"))
    }

    @Test fun serviceDisconnectAndOverallTimeoutAreTerminalAndRetryable() {
        capture()
        val connection = shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections.single()
        connection.onServiceDisconnected(component)
        await { script().contains("disconnected") }
        assertTrue(script().contains(", 1, true)"))
        bridge.retryBookScan()
        await { script().contains("__bookIdentityResult") }
        // A separate active capture with a dropped server callback exercises the flow deadline.
        callbacks.clear()
        capture()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
        assertTrue(script().contains("timed out"))
        assertTrue(script().contains("true)"))
    }

    private fun sourcedMetadata() = org.json.JSONObject("""{
        "title":"Synthetic", "author":"Test", "summary":"Sourced fixture", "genre":["Roman"],
        "year_published":2020, "_identity_verified":true, "_bibliographic_match":true
    }""")

    @Test fun invalidMetadataInferenceIsTerminalInsteadOfSilentlyReturningPartialReview() {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            for (raw in listOf("not JSON: private response", "{}", """{"summary":12,"main_idea":"","genres":[]}""")) {
                textResponse = raw
                val future = executor.submit<org.json.JSONObject> {
                    ScannedMetadataPostProcessor.apply(sourcedMetadata(), sourcedMetadata(), ScanModelSelection(profileId = "server"))
                }
                await { future.isDone }
                val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { future.get() }.cause!!
                assertTrue(error is LocalBookInference.SelectionFailure)
                assertFalse(error.message.orEmpty().contains("private"))
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun validMetadataInferenceStillCompletes() {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<org.json.JSONObject> {
                ScannedMetadataPostProcessor.apply(sourcedMetadata(), sourcedMetadata(), ScanModelSelection(profileId = "server"))
            }
            await { future.isDone }
            assertEquals("Localized fixture", future.get().getString("summary"))
            assertEquals("Fixture idea", future.get().getString("main_idea"))
        } finally { executor.shutdownNow() }
    }

    @Test fun invalidServerResultRemainsVisibleAndDoesNotWriteCatalog() {
        val file = capture()
        callbacks[0].onSuccess("not JSON: private photo contents", 0, 0, false, "server", "fixture")
        await { script().contains("no valid book result") }
        assertFalse(script().contains("private"))
        assertTrue(script().contains("true)"))
        assertTrue(file.isFile)
        assertEquals("""{"books":[]}""", File(activity.filesDir, "books-cache.json").readText())
    }

    @Test fun interruptedActivityRestoresActionableErrorWithCapturedPhoto() {
        val file = capture()
        controller.configurationChange(android.content.res.Configuration(activity.resources.configuration).apply {
            orientation = android.content.res.Configuration.ORIENTATION_LANDSCAPE
        })
        activity = controller.get()
        bridge = activity.BookSourceBridge()
        web = activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as WebView
        web.webViewClient.onPageFinished(web, "https://appassets.androidplatform.net/assets/www/mobile.html")
        assertTrue(script(), script().contains("interrupted"))
        assertTrue(script().contains("true)"))
        assertTrue(file.isFile)
    }
}
