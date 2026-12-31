package de.fgna.library

import android.app.Application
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
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ScanInferenceTest {
    private class Service {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val calls = mutableListOf<String>()
        var callback: ILlmStreamCallback? = null
        var legacy: ILlmCallback? = null
        var requestId = ""
        var cancelledId = ""
        private val binder = Binder()
        val api = Proxy.newProxyInstance(ILlmService::class.java.classLoader, arrayOf(ILlmService::class.java)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "getApiVersion" -> 6
                "isModelReady" -> true
                "getModelsJson" -> """[{"id":"local"}]"""
                "getProviderProfilesJson" -> """[{"id":"server","ready":true,"supportsText":true,"supportsImage":true}]"""
                "generateStreamingWithImage", "generateStreaming" -> {
                    calls += method.name
                    requestId = args!![0] as String
                    assertEquals("server", args[1])
                    callback = args.last() as ILlmStreamCallback
                    started.countDown()
                    null
                }
                "generateWithImage" -> {
                    calls += method.name
                    legacy = args!!.last() as ILlmCallback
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
        try { file.writeText("fixture"); block(file) } finally { file.delete() }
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
            assertEquals(listOf("generateWithImage"), service.calls)
        } finally { executor.shutdownNow() }
    }
}
