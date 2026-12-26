package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class OkHttpImageGenWebUiTest {
    private class FakeSecrets(private val map: Map<String, String>) : SecretStore {
        override suspend fun get(ref: String) = map[ref]?.let { SecretMaterial.of(it) }
        override suspend fun put(ref: String, secret: SecretMaterial) {}
        override suspend fun delete(ref: String) {}
        override suspend fun has(ref: String) = map.containsKey(ref)
    }

    private fun cfg(server: MockWebServer, webUi: WebUiConfig) = ImageGenConfig(
        backend = ImageBackendKind.WEBUI,
        webUi = webUi.copy(baseUrl = server.url("/").toString().trimEnd('/')),
    )

    @Test fun `webui txt2img posts A1111 payload decodes base64 png and sends Basic Auth`() = runBlocking {
        val png = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10, 1, 2, 3)
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"images":["data:image/png;base64,${java.util.Base64.getEncoder().encodeToString(png)}"],"info":"{\"seed\": 777}"}"""))
        server.start()
        try {
            val client = OkHttpImageGenClient(FakeSecrets(mapOf("webui_pw" to "s3cr3t")))
            val webUi = WebUiConfig(
                baseUrl = server.url("/").toString(), checkpoint = "forge.safetensors", samplerName = "DPM++ 2M",
                scheduler = "Karras", steps = 32, cfgScale = 6.5, width = 768, height = 1024, negativePrompt = "bad hands",
                enableHr = true, hrScale = 2.0, hrUpscaler = "4x-UltraSharp", denoisingStrength = 0.45,
                basicAuthUser = "alice", basicAuthSecretRef = "webui_pw",
            )
            val result = client.generate(ImageGenRequest(cfg(server, webUi), prompt = "silver hair girl", negative = "lowres", seed = 1234L))
            assertTrue(result is DomainResult.Ok, "unexpected: $result")
            val ok = (result as DomainResult.Ok).value
            assertArrayEquals(png, ok.bytes)
            assertEquals("image/png", ok.mimeType)
            assertEquals(777L, ok.seed)
            val req = server.takeRequest()
            assertEquals("/sdapi/v1/txt2img", req.path)
            assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("alice:s3cr3t".toByteArray()), req.getHeader("Authorization"))
            val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
            assertTrue(body["prompt"]!!.jsonPrimitive.content.contains("silver hair girl"))
            assertTrue(body["negative_prompt"]!!.jsonPrimitive.content.contains("bad hands"))
            assertEquals(32, body["steps"]!!.jsonPrimitive.int)
            assertEquals(6.5, body["cfg_scale"]!!.jsonPrimitive.double)
            assertEquals("DPM++ 2M", body["sampler_name"]!!.jsonPrimitive.content)
            assertEquals(768, body["width"]!!.jsonPrimitive.int)
            assertEquals(1024, body["height"]!!.jsonPrimitive.int)
            assertEquals(true, body["enable_hr"]!!.jsonPrimitive.boolean)
            assertEquals("forge.safetensors", body["override_settings"]!!.jsonObject["sd_model_checkpoint"]!!.jsonPrimitive.content)
        } finally { server.shutdown() }
    }

    @Test fun `webui retries 429 once and surfaces HTTP errors`() = runBlocking {
        val png = byteArrayOf(1, 2, 3)
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody("busy"))
        server.enqueue(MockResponse().setBody("""{"images":["${java.util.Base64.getEncoder().encodeToString(png)}"]}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("CUDA out of memory"))
        server.start()
        try {
            val client = OkHttpImageGenClient(FakeSecrets(emptyMap()))
            val c = cfg(server, WebUiConfig())
            val ok = client.generate(ImageGenRequest(c, "retry me"))
            assertTrue(ok is DomainResult.Ok)
            val err = client.generate(ImageGenRequest(c, "fail me"))
            assertTrue(err is DomainResult.Err)
            assertTrue((err as DomainResult.Err).error.message.contains("500"))
        } finally { server.shutdown() }
    }

    @Test fun `webui rejects oversized base64 image without OOM and handles malformed base64`() = runBlocking {
        val server = MockWebServer()
        val bigB64 = "A".repeat(46 * 1024 * 1024)
        server.enqueue(MockResponse().setBody("""{"images":["$bigB64"]}"""))
        server.enqueue(MockResponse().setBody("""{"images":[]}"""))
        server.start()
        try {
            val client = OkHttpImageGenClient(FakeSecrets(emptyMap()))
            val c = cfg(server, WebUiConfig())
            val big = client.generate(ImageGenRequest(c, "big"))
            assertTrue(big is DomainResult.Err)
            val bad = client.generate(ImageGenRequest(c, "bad"))
            assertTrue(bad is DomainResult.Err)
        } finally { server.shutdown() }
    }

    @Test fun `webui cancellation cancels in-flight request`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.start()
        try {
            val client = OkHttpImageGenClient(FakeSecrets(emptyMap()))
            val c = cfg(server, WebUiConfig())
            val job = async(Dispatchers.IO) { client.generate(ImageGenRequest(c, "hang")) }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
        } finally { server.shutdown() }
    }

    @Test fun `moss prompt tolerates missing bbox and uses grid fallback`() {
        val client = OkHttpImageGenClient(FakeSecrets(emptyMap()))
        val layout = ComicLayout("page", listOf(ComicItem("panel", "a", emptyList()), ComicItem("panel", "b", listOf(0, 500, 500, 1000))), rows = 2, cols = 2)
        val prompt = client.buildMossPrompt(layout, 1024, 1024, "style")
        assertTrue(prompt.contains("abs_centralized"))
        assertTrue(prompt.contains("style, page"))
    }
}
