package de.fgna.library

import android.os.Binder
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import de.fgna.androidllmservice.ILlmCallback
import de.fgna.androidllmservice.ILlmService
import de.fgna.androidllmservice.ILlmStreamCallback
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

class ScanModelRoutingTest {
    private class FakeService(
        var api: Int = 6,
        var models: String = """[{"id":"stable","name":"Renamed","active":false}]""",
        var defaultReady: Boolean = false,
        var imageError: String? = null,
        var dropCallback: Boolean = false,
        var profiles: String = """[{"id":"lan-123","ready":true,"supportsImage":true,"type":"model"},{"id":"agent-1","ready":true,"supportsText":true,"type":"agent"}]""",
    ) {
        val calls = mutableListOf<List<String>>()
        var requestId = ""
        var cancelledId = ""
        private val binder = Binder()
        val service: ILlmService = Proxy.newProxyInstance(
            ILlmService::class.java.classLoader,
            arrayOf(ILlmService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "getApiVersion" -> api
                "getModelsJson" -> models
                "getProviderProfilesJson" -> profiles
                "generateAgentStreaming" -> {
                    val params = requireNotNull(args)
                    calls.add(listOf(method.name, params[1] as String))
                    assertEquals("[]", params[3])
                    assertNull(params[4])
                    (params.last() as ILlmStreamCallback).onSuccess("agent answer", 0, 0, false, params[1] as String, "agent")
                    null
                }
                "isModelReady" -> defaultReady
                "generateStreaming", "generateStreamingWithImage" -> {
                    val params = requireNotNull(args)
                    calls.add(listOf(method.name, params[1] as String, params[2] as String))
                    requestId = params[0] as String
                    assertTrue(requestId.isNotBlank())
                    if (method.name == "generateStreamingWithImage") {
                        assertTrue((params[4] as ParcelFileDescriptor).fd >= 0)
                    }
                    val callback = params.last() as ILlmStreamCallback
                    val error = imageError.takeIf { method.name == "generateStreamingWithImage" }
                    if (dropCallback) null
                    else if (error == null) {
                        callback.onToken("ignored delta")
                        callback.onSuccess("complete", 0, 0, false, "on-device", "Renamed")
                    } else callback.onError(error, "synthetic error")
                    null
                }
                "cancelRequest" -> {
                    cancelledId = requireNotNull(args)[0] as String
                    true
                }
                "generate", "generateWithImage" -> {
                    calls.add(listOf(method.name))
                    (requireNotNull(args).last() as ILlmCallback).onSuccess("legacy", 0, 0, false)
                    null
                }
                else -> throw AssertionError("Unexpected method: " + method.name)
            }
        } as ILlmService
    }

    private fun withImage(block: (File) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("mock-cover", ".jpg", context.cacheDir)
        try {
            file.writeText("synthetic image descriptor test")
            block(file)
        } finally { file.delete() }
    }

    @Test fun explicitImageAndTextUseExactIdEvenWhenGlobalDefaultIsNotReady() = withImage { image ->
        val fake = FakeService()
        val selection = ScanModelSelection("stable")
        assertEquals("complete", LocalBookInference.generateWithImage(fake.service, image, "cover", selection))
        assertEquals("complete", LocalBookInference.generateWithImage(fake.service, image, "author crop", selection))
        fake.api = 2
        assertEquals("complete", LocalBookInference.generateText(fake.service, "summary", selection))
        assertEquals(listOf(
            listOf("generateStreamingWithImage", "on-device", "stable"),
            listOf("generateStreamingWithImage", "on-device", "stable"),
            listOf("generateStreaming", "on-device", "stable"),
        ), fake.calls)
    }

    @Test fun legacyDefaultUsesOnlyLegacyMethods() = withImage { image ->
        val fake = FakeService(api = 0, defaultReady = true)
        val selection = ScanModelSelection()
        assertEquals("legacy", LocalBookInference.generateWithImage(fake.service, image, "cover", selection))
        assertEquals("legacy", LocalBookInference.generateText(fake.service, "summary", selection))
        assertEquals(listOf(listOf("generateWithImage"), listOf("generate")), fake.calls)
    }

    @Test fun timeoutCancelsTheExactRequestWithoutFallback() {
        val fake = FakeService(dropCallback = true, defaultReady = true)
        assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateText(fake.service, "summary", ScanModelSelection("stable"), timeoutSeconds = 0)
        }
        assertEquals(fake.requestId, fake.cancelledId)
        assertEquals(listOf(listOf("generateStreaming", "on-device", "stable")), fake.calls)
    }

    @Test fun explicitFailuresNeverSwitchToTheDefault() = withImage { image ->
        val selection = ScanModelSelection("stable")
        val fake = FakeService(api = 5, defaultReady = true)
        assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateWithImage(fake.service, image, "cover", selection)
        }
        fake.api = 6
        fake.models = "[]"
        assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateText(fake.service, "summary", selection)
        }
        assertTrue(fake.calls.isEmpty())
        fake.models = """[{"id":"stable","name":"Text only"}]"""
        fake.imageError = "MODEL_CAPABILITY_MISMATCH"
        assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateWithImage(fake.service, image, "cover", selection)
        }
        assertEquals(listOf(listOf("generateStreamingWithImage", "on-device", "stable")), fake.calls)
    }

    @Test fun exactNetworkImageAndAgentTextRoutingWithNoToolCapabilities() = withImage { image ->
        val fake = FakeService()
        val selection = ScanModelSelection(profileId = "lan-123", textProfileId = "agent-1")
        assertEquals("complete", LocalBookInference.generateWithImage(fake.service, image, "cover", selection))
        assertEquals("agent answer", LocalBookInference.generateText(fake.service, "summary", selection))
        assertEquals(listOf(listOf("generateStreamingWithImage", "lan-123", ""),
            listOf("generateAgentStreaming", "agent-1")), fake.calls)
        fake.profiles = "[]"
        assertThrows(LocalBookInference.SelectionFailure::class.java) {
            LocalBookInference.generateWithImage(fake.service, image, "cover", selection)
        }
        assertEquals(2, fake.calls.size)
    }
}
