package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OkHttpImageGenClientTest {
    private class Secrets : SecretStore {
        override suspend fun get(ref:String)=null
        override suspend fun put(ref:String,secret:SecretMaterial) {}
        override suspend fun delete(ref:String) {}
        override suspend fun has(ref:String)=false
    }
    private class Media(private val data:Map<String,ByteArray>) : MediaAttachmentStore {
        override suspend fun put(attachmentId:String,bytes:ByteArray)=DomainResult.Ok(Unit)
        override suspend fun get(attachmentId:String)=DomainResult.Ok(data[attachmentId])
        override suspend fun delete(attachmentId:String)=DomainResult.Ok(Unit)
    }
    private fun config(server:MockWebServer,model:String="nai-diffusion-4-5-full",backend:ImageBackendKind=ImageBackendKind.NAI):ImageGenConfig {
        val url=server.url("/").toString().trimEnd('/')
        return if(backend==ImageBackendKind.NAI) ImageGenConfig(backend=backend,naiEndpoints=listOf(NaiEndpoint("e","test",url)),naiPlans=listOf(NaiPlan("p","plan","e",model=model)))
        else ImageGenConfig(backend=backend,comfyServers=listOf(ComfyServer("c","comfy",url)),comfyPresets=listOf(ComfyPreset("w","workflow","c",kind=ComfyPresetKind.ILLUSTRATION,mode=ComfyPresetMode.CUSTOM,workflowJson="""{"1":{"class_type":"KSampler","inputs":{"seed":"%seed%","width":"%width%","height":"%height%","text":"%prompt%"}}}""")))
    }
    private fun zip(bytes:ByteArray):ByteArray=ByteArrayOutputStream().also { out->ZipOutputStream(out).use { z->z.putNextEntry(ZipEntry("image.png"));z.write(bytes);z.closeEntry() } }.toByteArray()

    @Test fun naiCaptionsMediumVibePreciseAndZip()=runBlocking {
        val server=MockWebServer();server.enqueue(MockResponse().setBody(Buffer().write(zip(byteArrayOf(1,2,3)))));server.enqueue(MockResponse().setBody(Buffer().write(zip(byteArrayOf(7)))));server.enqueue(MockResponse().setBody(Buffer().write(zip(byteArrayOf(8)))));server.start()
        try {
            val cfg=config(server,"nai-diffusion-4-5-full").copy(
                vibes=listOf(NaiVibeItem("v","vibe","v-media",mapOf("v5full" to "encoded-vibe","v4-5full" to "encoded-vibe"))),
                preciseReferences=listOf(NaiPreciseRefItem("r","ref","ref-media",PreciseReferenceType.STYLE)),
                naiPlans=listOf(NaiPlan("p","plan","e",model="nai-diffusion-4-5-full",activeVibes=listOf(NaiVibeRef("v",0.4)),activePreciseRefs=listOf(NaiPreciseRefConfig("r",0.8,0.3))))
            )
            val client=OkHttpImageGenClient(Secrets(),media=Media(mapOf("ref-media" to byteArrayOf(4,5))))
            val result=client.generate(ImageGenRequest(cfg,"wide scene",characters=listOf(ImageCharacterPrompt("A","girl, red hair"),ImageCharacterPrompt("B","boy, blue hair"))))
            assertTrue(result is DomainResult.Ok)
            val request=server.takeRequest();val raw=request.body.readUtf8()
            val requestJson=raw.substringAfter("name=\"request\"").substringAfter("\r\n\r\n").substringBefore("\r\n--")
            val p=Json.parseToJsonElement(requestJson).jsonObject["parameters"]!!.jsonObject
            assertEquals(2,p["v4_prompt"]!!.jsonObject["caption"]!!.jsonObject["char_captions"]!!.jsonArray.size)
            assertTrue(p["director_reference_images_cached"]!=null);assertTrue(raw.contains("director_ref_0"))
            assertEquals(1,p["director_reference_information_extracted"]!!.jsonArray[0].jsonPrimitive.int)
            assertEquals(0.8,p["director_reference_strength_values"]!!.jsonArray[0].jsonPrimitive.double)
            assertEquals(0.7,p["director_reference_secondary_strength_values"]!!.jsonArray[0].jsonPrimitive.double)
            val medium=config(server,"nai-diffusion-5-full-medium")
            assertTrue(client.generate(ImageGenRequest(medium,"scene")) is DomainResult.Ok)
            val mediumP=Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["parameters"]!!.jsonObject
            assertEquals(14,mediumP["steps"]!!.jsonPrimitive.int);assertEquals("k_euler_ancestral",mediumP["sampler"]!!.jsonPrimitive.content)
            assertNull(mediumP["director_reference_images_cached"])
            val vibeCfg=cfg.copy(naiPlans=cfg.naiPlans.map { it.copy(activePreciseRefs=emptyList()) })
            assertTrue(client.generate(ImageGenRequest(vibeCfg,"scene")) is DomainResult.Ok)
            val vibeP=Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["parameters"]!!.jsonObject
            assertEquals("encoded-vibe",vibeP["reference_image_multiple_cached"]!!.jsonArray[0].jsonObject["data"]!!.jsonPrimitive.content)
            assertEquals(0.4,vibeP["reference_strength_multiple"]!!.jsonArray[0].jsonPrimitive.double)
        } finally {server.shutdown()}
    }

    @Test fun encodeVibeUsesNovelAiWireFieldsAndReturnsBase64()=runBlocking {
        val server=MockWebServer();val encoded=ByteArray(128){it.toByte()};server.enqueue(MockResponse().setBody(Buffer().write(encoded)));server.start()
        try {
            val endpoint=NaiEndpoint("n","NAI",server.url("/").toString())
            val value=OkHttpImageGenClient(Secrets()).encodeVibe(endpoint,"nai-diffusion-4-5-full",byteArrayOf(1,2,3))
            assertEquals(java.util.Base64.getEncoder().encodeToString(encoded),(value as DomainResult.Ok).value)
            val request=server.takeRequest();assertEquals("/ai/encode-vibe",request.path)
            val json=Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("AQID",json["image"]!!.jsonPrimitive.content);assertEquals(1,json["information_extracted"]!!.jsonPrimitive.int)
        } finally {server.shutdown()}
    }

    @Test fun retries429HonorsRetryAfterButDoesNotRetry400()=runBlocking {
        val server=MockWebServer();server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After","0").setBody("busy"));server.enqueue(MockResponse().setBody(Buffer().write(zip(byteArrayOf(9)))));server.start()
        try {val client=OkHttpImageGenClient(Secrets());assertTrue(client.generate(ImageGenRequest(config(server),"x")) is DomainResult.Ok);assertEquals(2,server.requestCount)} finally{server.shutdown()}
        val bad=MockWebServer();bad.enqueue(MockResponse().setResponseCode(400).setBody("invalid"));bad.start()
        try {val client=OkHttpImageGenClient(Secrets());val result=client.generate(ImageGenRequest(config(bad),"x"));assertTrue(result is DomainResult.Err);assertEquals(1,bad.requestCount);assertTrue((result as DomainResult.Err).error.toString().contains("400"))} finally{bad.shutdown()}
    }

    @Test fun comfyWorkflowNumbersMossAndExactViewQuery()=runBlocking {
        val server=MockWebServer();server.enqueue(MockResponse().setBody("{\"prompt_id\":\"id1\"}"));server.enqueue(MockResponse().setBody("{\"id1\":{\"outputs\":{\"1\":{\"images\":[{\"filename\":\"a b.png\",\"subfolder\":\"foo/bar\",\"type\":\"output\"}]}}}}"));server.enqueue(MockResponse().setBody("binary"));server.start()
        try {
            val client=OkHttpImageGenClient(Secrets());val cfg=config(server,backend=ImageBackendKind.COMFYUI)
            val layout=ComicLayout("page",listOf(ComicItem("character","runs",listOf(0,0,500,500))))
            val moss=client.buildMossPrompt(layout,832,1216,"style");assertTrue(moss.contains("abs_centralized"));assertTrue(moss.contains("style, page"))
            assertTrue(client.generate(ImageGenRequest(cfg,"scene",seed=42,comicLayout=layout)) is DomainResult.Ok)
            val posted=Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["prompt"]!!.jsonObject["1"]!!.jsonObject["inputs"]!!.jsonObject
            assertEquals(42,posted["seed"]!!.jsonPrimitive.long);assertEquals(832,posted["width"]!!.jsonPrimitive.int);assertEquals(1216,posted["height"]!!.jsonPrimitive.int)
            server.takeRequest();val view=server.takeRequest().requestUrl!!
            assertEquals("a b.png",view.queryParameter("filename"));assertEquals("foo/bar",view.queryParameter("subfolder"));assertEquals("output",view.queryParameter("type"))
        } finally{server.shutdown()}
    }

    @Test fun endpointSemaphoreLimitsConcurrentNovelAiCalls()=runBlocking {
        val server=MockWebServer()
        repeat(2){server.enqueue(MockResponse().setBody(Buffer().write(zip(byteArrayOf(3)))).setBodyDelay(80,TimeUnit.MILLISECONDS))};server.start()
        try {
            val base=config(server).copy(naiEndpoints=listOf(NaiEndpoint("e","test",server.url("/").toString(),maxConcurrency=1)))
            val client=OkHttpImageGenClient(Secrets())
            coroutineScope { val a=async{client.generate(ImageGenRequest(base,"a"))};val b=async{client.generate(ImageGenRequest(base,"b"))};assertTrue(a.await() is DomainResult.Ok);assertTrue(b.await() is DomainResult.Ok) }
            assertEquals(2,server.requestCount)
        } finally {server.shutdown()}
    }

    @Test fun objectInfoAndCancellationCancelInFlightCall()=runBlocking {
        val server=MockWebServer();server.enqueue(MockResponse().setBody("{}"));server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));server.start()
        try {
            val client=OkHttpImageGenClient(Secrets());assertTrue(client.comfyObjectInfo(ComfyServer("c","c",server.url("/").toString())) is DomainResult.Ok)
            val cfg=config(server,backend=ImageBackendKind.COMFYUI)
            val job=async { client.generate(ImageGenRequest(cfg,"x")) };server.takeRequest();job.cancelAndJoin();assertTrue(job.isCancelled)
        } finally{server.shutdown()}
    }

    @Test fun oversizedResponseIsRejected()=runBlocking {
        val server=MockWebServer();server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(32*1024*1024+1))));server.start()
        try {val result=OkHttpImageGenClient(Secrets()).generate(ImageGenRequest(config(server),"x"));assertTrue(result is DomainResult.Err)} finally{server.shutdown()}
    }

    @Test fun naiQualityTagsOverrideTakesPrecedenceOverArtistAndDefault()=runBlocking {
        val server=MockWebServer();server.enqueue(MockResponse().setBody(Buffer().write(zip(byteArrayOf(7)))));server.start()
        try {
            val base=config(server)
            val cfg=base.copy(
                artistPresets=listOf(ArtistPreset("a1","Style",positiveTags="artist_tag",qualityTags="artist_quality",negativeTags="artist_neg")),
                naiPlans=listOf(base.naiPlans.first().copy(artistPresetId="a1",qualityTagsOverride="custom_plan_quality")),
            )
            assertTrue(OkHttpImageGenClient(Secrets()).generate(ImageGenRequest(cfg,"1girl")) is DomainResult.Ok)
            val body=Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val input=body["input"]!!.jsonPrimitive.content
            assertTrue(input.contains("artist_tag"))
            assertTrue(input.contains("custom_plan_quality"))
            assertFalse(input.contains("artist_quality"))
        } finally { server.shutdown() }
    }

    @Test fun comfySimpleModeAssemblesExecutableWorkflowFromSimpleConfig()=runBlocking {
        val server=MockWebServer()
        server.enqueue(MockResponse().setBody("{\"prompt_id\":\"simple-1\"}"))
        server.enqueue(MockResponse().setBody("{\"simple-1\":{\"outputs\":{\"10\":{\"images\":[{\"filename\":\"out.png\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}"))
        server.enqueue(MockResponse().setBody("png-bytes"))
        server.start()
        try {
            val cfg=ImageGenConfig(
                backend=ImageBackendKind.COMFYUI,
                comfyServers=listOf(ComfyServer("s1","Local",server.url("/").toString())),
                comfyPresets=listOf(ComfyPreset("c1","Simple","s1",ComfyPresetKind.ILLUSTRATION,ComfyPresetMode.SIMPLE,ComfySimpleConfig(checkpoint="sdxl.safetensors",lora="detail.safetensors",loraStrength=0.8,steps=25,cfg=6.5,sampler="euler_ancestral",scheduler="karras"),workflowJson="{}")),
            )
            val res=OkHttpImageGenClient(Secrets()).generate(ImageGenRequest(cfg,"1girl, sunset",negative="lowres",seed=99))
            assertTrue(res is DomainResult.Ok)
            val promptGraph=Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["prompt"]!!.jsonObject
            assertEquals("CheckpointLoaderSimple",promptGraph["1"]!!.jsonObject["class_type"]!!.jsonPrimitive.content)
            assertEquals("sdxl.safetensors",promptGraph["1"]!!.jsonObject["inputs"]!!.jsonObject["ckpt_name"]!!.jsonPrimitive.content)
            assertEquals("LoraLoader",promptGraph["4"]!!.jsonObject["class_type"]!!.jsonPrimitive.content)
            assertEquals("1girl, sunset",promptGraph["5"]!!.jsonObject["inputs"]!!.jsonObject["text"]!!.jsonPrimitive.content)
            assertEquals(99L,promptGraph["8"]!!.jsonObject["inputs"]!!.jsonObject["seed"]!!.jsonPrimitive.long)
            assertEquals(25,promptGraph["8"]!!.jsonObject["inputs"]!!.jsonObject["steps"]!!.jsonPrimitive.int)
        } finally { server.shutdown() }
    }
}
