package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Native NovelAI and ComfyUI client. Every response image is capped before buffering. */
class OkHttpImageGenClient(
    private val secrets: SecretStore,
    private val http: OkHttpClient = OkHttpClient.Builder().build(),
    private val media: MediaAttachmentStore? = null,
) : ImageGenClient {
    private val gates = ConcurrentHashMap<String, Semaphore>()

    override suspend fun generate(request: ImageGenRequest): DomainResult<GeneratedImage> = when (request.config.backend) {
        ImageBackendKind.NAI -> generateNai(request)
        ImageBackendKind.COMFYUI -> generateComfy(request)
        ImageBackendKind.WEBUI -> generateWebUi(request)
    }

    private suspend fun generateNai(r: ImageGenRequest): DomainResult<GeneratedImage> {
        val plan = r.config.naiPlans.firstOrNull() ?: return fail("No NovelAI plan configured")
        val endpoint = r.config.naiEndpoints.firstOrNull { it.id == plan.endpointId } ?: return fail("NovelAI endpoint not found")
        val gate = gates.computeIfAbsent("nai:${endpoint.id}") { Semaphore(endpoint.maxConcurrency.coerceAtLeast(1)) }
        gate.acquireCancellable()
        try {
            val secret = endpoint.secretRef?.let { secrets.get(it)?.unsafeReveal() }.orEmpty()
            val model = plan.model
            val v5Medium = model == "nai-diffusion-5-full-medium"
            val isV4 = model.startsWith("nai-diffusion-4-5") || model.startsWith("nai-diffusion-5")
            val artist = plan.artistPresetId?.let { id -> r.config.artistPresets.firstOrNull { it.id == id } }
            val qualityTags = plan.qualityTagsOverride?.takeIf(String::isNotBlank)
                ?: artist?.qualityTags?.takeIf(String::isNotBlank)
                ?: naiDefaultQualityTags(model)
            val prompt = listOf(artist?.positiveTags, r.prompt, r.nl.takeIf(String::isNotBlank), qualityTags)
                .filterNotNull().filter(String::isNotBlank).joinToString(", ")
            val negative = if (v5Medium) {
                ""
            } else {
                val baseNegative = plan.negativeOverride?.takeIf(String::isNotBlank)
                    ?: artist?.negativeTags?.takeIf(String::isNotBlank)
                    ?: naiDefaultUndesired(model)
                listOf(r.negative, baseNegative).filter(String::isNotBlank).joinToString(", ")
            }
            val precise = if (v5Medium) emptyList() else plan.activePreciseRefs.take(16).mapNotNull { active ->
                val item = r.config.preciseReferences.firstOrNull { it.id == active.referenceId } ?: return@mapNotNull null
                val bytes = (media?.get(item.mediaId) as? DomainResult.Ok)?.value ?: return@mapNotNull null
                if (bytes.size > MAX_IMAGE) throw IOException("Precise reference exceeds 32 MiB")
                val caption = when (item.type) {
                    PreciseReferenceType.CHARACTER -> "character"
                    PreciseReferenceType.STYLE -> "style"
                    PreciseReferenceType.CHARACTER_AND_STYLE -> "character and style"
                }
                PreciseRef(item, active, bytes, caption)
            }
            val activeVibes = if (precise.isEmpty() && isV4 && !model.startsWith("nai-diffusion-5")) plan.activeVibes.mapNotNull { ref ->
                val vibe = r.config.vibes.firstOrNull { it.id == ref.vibeId } ?: return@mapNotNull null
                if (vibe.encodedByModel[vibeModelKey(model)].isNullOrBlank()) null else ref to vibe
            } else emptyList()
            val parameters = buildJsonObject {
                val dimensions = if (r.orientation == ImageOrientation.PORTRAIT) plan.portraitSize else plan.landscapeSize
                put("width", dimensions.substringBefore('x').toIntOrNull() ?: 832)
                put("height", dimensions.substringAfter('x').toIntOrNull() ?: 1216)
                put("seed", r.seed); put("steps", if (v5Medium) 14 else plan.steps)
                put("sampler", if (v5Medium) "k_euler_ancestral" else plan.sampler)
                put("noise_schedule", plan.noiseSchedule); put("scale", plan.scale)
                put("cfg_rescale", if (v5Medium) 0 else plan.cfgRescale)
                put("n_samples", 1); put("ucPreset", 3); put("qualityToggle", true)
                put("negative_prompt", negative)
                if (isV4) {
                    val chars = buildJsonArray { r.characters.forEach { add(charCaption(it.tag)) } }
                    put("v4_prompt", buildJsonObject { put("caption", buildJsonObject { put("base_caption", prompt); put("char_captions", chars) }); put("use_coords", false); put("use_order", true) })
                    put("v4_negative_prompt", buildJsonObject { put("caption", buildJsonObject { put("base_caption", negative); put("char_captions", buildJsonArray { r.characters.forEach { add(charCaption("")) } }) }); put("legacy_uc", false) })
                    put("reference_image_multiple_cached", buildJsonArray {})
                } else put("prompt", prompt)
                if (!isV4) {
                    put("reference_image_multiple", buildJsonArray {})
                    put("reference_information_extracted_multiple", buildJsonArray {})
                    put("reference_strength_multiple", buildJsonArray {})
                }
                if (activeVibes.isNotEmpty()) {
                    put("reference_image_multiple_cached", buildJsonArray {
                        activeVibes.forEach { (_, vibe) ->
                            val encoded = vibe.encodedByModel.getValue(vibeModelKey(model))
                            add(buildJsonObject { put("cache_secret_key", "${vibe.id}:${vibeModelKey(model)}"); put("data", encoded) })
                        }
                    })
                    put("reference_strength_multiple", buildJsonArray { activeVibes.forEach { (ref, _) -> add(ref.strength.coerceIn(0.0, 1.0)) } })
                }
                if (precise.isNotEmpty()) {
                    put("director_reference_descriptions", buildJsonArray { precise.forEach { ref -> add(buildJsonObject { put("caption", buildJsonObject { put("base_caption", ref.caption); put("char_captions", buildJsonArray {}) }); put("legacy_uc", false) }) } })
                    put("director_reference_information_extracted", buildJsonArray { precise.forEach { add(1) } })
                    put("director_reference_strength_values", buildJsonArray { precise.forEach { add(refStrength(it).coerceIn(0.0, if (model.startsWith("nai-diffusion-5")) 5.0 else 1.0)) } })
                    put("director_reference_secondary_strength_values", buildJsonArray { precise.forEach { add(if (model.startsWith("nai-diffusion-5")) 0.0 else (1 - it.active.fidelity).coerceIn(0.0, 1.0)) } })
                    put("director_reference_images_cached", buildJsonArray { precise.forEachIndexed { i, _ -> add(buildJsonObject { put("cache_secret_key", "director:$i"); put("data", "director_ref_$i") }) } })
                }
            }
            val bodyJson = buildJsonObject { put("input", prompt); put("model", model); put("action", "generate"); put("parameters", parameters) }.toString()
            val body = if (precise.isEmpty()) bodyJson.toRequestBody(JSON) else MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("request", null, bodyJson.toRequestBody("application/json".toMediaType()))
                .also { builder -> precise.forEachIndexed { i, ref -> builder.addFormDataPart("director_ref_$i", "ref_$i.png", ref.bytes.toRequestBody("image/png".toMediaType())) } }.build()
            for (attempt in 0 until MAX_ATTEMPTS) {
                try {
                    val req = Request.Builder().url(naiEndpoint(endpoint.baseUrl, "generate-image")).post(body)
                        .apply { if (secret.isNotBlank()) header("Authorization", "Bearer $secret") }.build()
                    executeCancellable(req).use { response ->
                        if (!response.isSuccessful) {
                            val message = "NovelAI HTTP ${response.code}: ${readError(response.body?.byteStream())}"
                            if (response.code != 429 || attempt == MAX_ATTEMPTS - 1) return fail(message, response.code)
                            delay(retryDelay(response.header("Retry-After"), attempt))
                            return@use
                        }
                        val bytes = readLimited(response.body?.byteStream() ?: throw IOException("Empty NovelAI response"))
                        return DomainResult.Ok(unzipFirst(bytes))
                    }
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (io: IOException) {
                    if (attempt == MAX_ATTEMPTS - 1) return fail(io.message ?: "NovelAI network failure")
                    delay(500L shl attempt)
                }
            }
            return fail("NovelAI request failed")
        } finally { gate.release() }
    }

    override suspend fun encodeVibe(endpoint: NaiEndpoint, model: String, image: ByteArray): DomainResult<String> {
        if (image.size > MAX_IMAGE) return fail("Image exceeds 32 MiB")
        val gate = gates.computeIfAbsent("nai:${endpoint.id}") { Semaphore(endpoint.maxConcurrency.coerceAtLeast(1)) }
        gate.acquireCancellable()
        try {
            val secret = endpoint.secretRef?.let { secrets.get(it)?.unsafeReveal() }.orEmpty()
            val payload = buildJsonObject { put("image", java.util.Base64.getEncoder().encodeToString(image)); put("information_extracted", 1); put("model", model) }.toString().toRequestBody(JSON)
            repeat(MAX_ATTEMPTS) { attempt ->
                try {
                    val req = Request.Builder().url(naiEndpoint(endpoint.baseUrl, "encode-vibe")).post(payload).apply { if(secret.isNotBlank()) header("Authorization", "Bearer $secret") }.build()
                    executeCancellable(req).use { response ->
                        if (!response.isSuccessful) {
                            val message = "NovelAI vibe HTTP ${response.code}: ${readError(response.body?.byteStream())}"
                            if (response.code != 429 || attempt == MAX_ATTEMPTS - 1) return fail(message, response.code)
                            delay(retryDelay(response.header("Retry-After"), attempt))
                            return@use
                        }
                        val bytes = readLimited(response.body?.byteStream() ?: throw IOException("Empty vibe response"))
                        if (bytes.size < 100) return fail("Vibe encoding data is unexpectedly short")
                        return DomainResult.Ok(java.util.Base64.getEncoder().encodeToString(bytes))
                        delay(retryDelay(response.header("Retry-After"), attempt))
                    }
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (error: IOException) { if(attempt == MAX_ATTEMPTS - 1) return fail(error.message ?: "Vibe encoding failed"); delay(500L shl attempt) }
            }
            return fail("Vibe encoding failed")
        } finally { gate.release() }
    }

    override suspend fun comfyObjectInfo(server: ComfyServer): DomainResult<String> = getText(endpointUrl(server.baseUrl, "object_info"))

    private suspend fun generateComfy(r: ImageGenRequest): DomainResult<GeneratedImage> {
        val server = r.config.comfyServers.firstOrNull() ?: return fail("No ComfyUI server configured")
        val preset = r.config.comfyPresets.firstOrNull { it.serverId == server.id } ?: return fail("No ComfyUI preset configured")
        val gate = gates.computeIfAbsent("comfy:${server.id}") { Semaphore(server.maxConcurrency.coerceAtLeast(1)) }
        gate.acquireCancellable()
        try {
            val dimensions = if (r.orientation == ImageOrientation.PORTRAIT) preset.portraitSize else preset.landscapeSize
            val width = dimensions.substringBefore('x').toIntOrNull() ?: 832
            val height = dimensions.substringAfter('x').toIntOrNull() ?: 1216
            val comicLayout = r.comicLayout
            val prompt = if (preset.kind == ComfyPresetKind.COMIC && comicLayout != null)
                buildMossPrompt(comicLayout, width, height, r.prompt) else r.prompt
            val workflow = when (preset.mode) {
                ComfyPresetMode.SIMPLE -> buildSimpleWorkflow(preset, prompt, r.negative, r.seed, width, height)
                    ?: return fail("ComfyUI simple mode requires a checkpoint or model name")
                ComfyPresetMode.CUSTOM -> renderWorkflowTemplate(preset.workflowJson, prompt, r.negative, r.seed, width, height, r.nl)
            }
            val submitted = requestJson(endpointUrl(server.baseUrl, "prompt"), buildJsonObject { put("prompt", Json.parseToJsonElement(workflow)) }.toString())
            val id = (submitted as? DomainResult.Ok)?.value?.let { Json.parseToJsonElement(it).jsonObject["prompt_id"]?.jsonPrimitive?.content }
                ?: return (submitted as? DomainResult.Err) ?: fail("ComfyUI response missing prompt_id")
            val deadline = System.currentTimeMillis() + 600_000
            while (System.currentTimeMillis() < deadline) {
                delay(500)
                val history = getText(endpointUrl(server.baseUrl, "history/$id"))
                if (history is DomainResult.Err) return history
                val root = runCatching { Json.parseToJsonElement((history as DomainResult.Ok).value).jsonObject[id]?.jsonObject }.getOrNull()
                val out = root?.get("outputs")?.jsonObject?.values?.firstNotNullOfOrNull { node ->
                    val obj = node.jsonObject
                    (obj["images"] as? JsonArray)?.firstOrNull() ?: (obj["gifs"] as? JsonArray)?.firstOrNull()
                }?.jsonObject
                if (out != null) {
                    val filename = out["filename"]?.jsonPrimitive?.content ?: continue
                    val subfolder = out["subfolder"]?.jsonPrimitive?.content.orEmpty()
                    val type = out["type"]?.jsonPrimitive?.content ?: "output"
                    val url = endpointUrl(server.baseUrl, "view").toHttpUrl().newBuilder()
                        .addQueryParameter("filename", filename).addQueryParameter("subfolder", subfolder).addQueryParameter("type", type).build()
                    return getImage(url.toString())
                }
            }
            return fail("ComfyUI timed out")
        } finally { gate.release() }
    }

    private suspend fun requestJson(url: String, json: String, secretRef: String? = null): DomainResult<String> {
        val secret = secretRef?.let { secrets.get(it)?.unsafeReveal() }.orEmpty()
        val request = Request.Builder().url(url).post(json.toRequestBody(JSON)).apply { if (secret.isNotBlank()) header("Authorization", "Bearer $secret") }.build()
        return executeText(request)
    }
    private suspend fun getText(url: String): DomainResult<String> = executeText(Request.Builder().url(url).get().build())

    private suspend fun generateWebUi(r: ImageGenRequest): DomainResult<GeneratedImage> {
        val webUi = r.config.webUi
        val base = webUi.baseUrl.trim().trimEnd('/').removeSuffix("/sdapi/v1/txt2img").removeSuffix("/sdapi/v1")
        if (base.isBlank()) return fail("WebUI base URL is blank")
        val gate = gates.computeIfAbsent("webui:$base") { Semaphore(1) }
        gate.acquireCancellable()
        try {
            val secret = webUi.basicAuthSecretRef?.takeIf(String::isNotBlank)?.let { ref ->
                runCatching { secrets.get(ref)?.unsafeReveal() }.getOrNull()
            }.orEmpty()
            val authHeader = if (webUi.basicAuthUser.isNotBlank() || secret.isNotBlank()) {
                Credentials.basic(webUi.basicAuthUser, secret)
            } else null
            var (width, height) = webUi.width.coerceIn(64, 4096) to webUi.height.coerceIn(64, 4096)
            if (r.orientation == ImageOrientation.LANDSCAPE && width < height) { val t = width; width = height; height = t }
            if (r.orientation == ImageOrientation.PORTRAIT && width > height) { val t = width; width = height; height = t }
            val prompt = listOf(r.prompt, r.nl.takeIf(String::isNotBlank))
                .filterNotNull().filter(String::isNotBlank).joinToString(", ")
            val negative = listOf(r.negative, webUi.negativePrompt)
                .filter(String::isNotBlank).distinct().joinToString(", ")
            val payload = buildJsonObject {
                put("prompt", prompt)
                put("negative_prompt", negative)
                put("steps", webUi.steps.coerceIn(1, 150))
                put("cfg_scale", webUi.cfgScale)
                put("sampler_name", webUi.samplerName.ifBlank { "Euler a" })
                put("scheduler", webUi.scheduler.ifBlank { "Automatic" })
                put("width", width)
                put("height", height)
                put("seed", r.seed)
                put("batch_size", 1)
                put("n_iter", 1)
                put("enable_hr", webUi.enableHr)
                if (webUi.enableHr) {
                    put("hr_scale", webUi.hrScale)
                    put("hr_upscaler", webUi.hrUpscaler.ifBlank { "Latent" })
                    put("denoising_strength", webUi.denoisingStrength.coerceIn(0.0, 1.0))
                }
                if (webUi.checkpoint.isNotBlank()) {
                    put("override_settings", buildJsonObject { put("sd_model_checkpoint", webUi.checkpoint.trim()) })
                }
            }.toString()
            for (attempt in 0 until MAX_ATTEMPTS) {
                try {
                    val reqBuilder = Request.Builder().url("$base/sdapi/v1/txt2img").post(payload.toRequestBody(JSON))
                    if (authHeader != null) reqBuilder.header("Authorization", authHeader)
                    executeCancellable(reqBuilder.build()).use { response ->
                        if (!response.isSuccessful) {
                            val message = "WebUI HTTP ${response.code}: ${readError(response.body?.byteStream())}"
                            if (response.code != 429 || attempt == MAX_ATTEMPTS - 1) return fail(message, response.code)
                            delay(retryDelay(response.header("Retry-After"), attempt))
                            return@use
                        }
                        val bodyBytes = readLimited(response.body?.byteStream() ?: throw IOException("Empty WebUI response"), MAX_WEBUI_JSON_BYTES)
                        return parseWebUiResponse(bodyBytes)
                    }
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (io: IOException) {
                    if (attempt == MAX_ATTEMPTS - 1) return fail(io.message ?: "WebUI network failure")
                    delay(500L shl attempt)
                }
            }
            return fail("WebUI request failed")
        } finally { gate.release() }
    }

    private fun parseWebUiResponse(bytes: ByteArray): DomainResult<GeneratedImage> = try {
        val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        val first = (root["images"] as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull
            ?: return fail("WebUI response contains no images")
        val b64 = first.substringAfter("base64,", first)
            .filter { !it.isWhitespace() }
        val maxB64Chars = ((MAX_IMAGE.toLong() + 2L) / 3L) * 4L + 16L
        if (b64.length > maxB64Chars) return fail("WebUI image exceeds 32 MiB")
        val rawBytes = readLimited(java.util.Base64.getDecoder().decode(b64).inputStream(), MAX_IMAGE)
        if (rawBytes.isEmpty()) return fail("WebUI returned an empty image")
        val seed = (root["info"]?.jsonPrimitive?.contentOrNull)?.let { info ->
            runCatching { Json.parseToJsonElement(info).jsonObject["seed"]?.jsonPrimitive?.longOrNull }.getOrNull()
        }
        DomainResult.Ok(GeneratedImage(rawBytes, "image/png", seed))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        fail("Invalid WebUI image response: ${error.message ?: "decode error"}")
    }

    private suspend fun getImage(url: String): DomainResult<GeneratedImage> = try {
        executeCancellable(Request.Builder().url(url).get().build()).use { response ->
            if (!response.isSuccessful) fail("ComfyUI HTTP ${response.code}: ${readError(response.body?.byteStream())}", response.code)
            else {
                val bytes = readLimited(response.body?.byteStream() ?: throw IOException("Empty ComfyUI image response"))
                DomainResult.Ok(GeneratedImage(bytes, response.header("Content-Type")?.substringBefore(';') ?: "image/png"))
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled } catch (error: IOException) { fail(error.message ?: "ComfyUI request failed") }
    private suspend fun executeText(request: Request): DomainResult<String> = try {
        executeCancellable(request).use { response ->
            if (!response.isSuccessful) fail("HTTP ${response.code}: ${readError(response.body?.byteStream())}", response.code)
            else {
                val bytes = readLimited(response.body?.byteStream() ?: throw IOException("Empty response"))
                DomainResult.Ok(bytes.toString(Charsets.UTF_8))
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled } catch (error: IOException) { fail(error.message ?: "Image request failed") }

    private suspend fun executeCancellable(request: Request): Response = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
    }

    fun buildSimpleWorkflow(preset: ComfyPreset, prompt: String, negative: String, seed: Long, width: Int, height: Int): String? {
        val cfg = preset.simpleConfig
        val model = cfg.checkpoint.trim()
        if (model.isEmpty()) return null
        val nodes = linkedMapOf<String, JsonObject>()
        val isUnet = cfg.clip.isNotBlank() && cfg.vae.isNotBlank()
        var modelRef: JsonArray
        var clipRef: JsonArray
        val vaeRef: JsonArray
        if (isUnet) {
            nodes["1"] = buildJsonObject {
                put("class_type", if (model.endsWith(".gguf", ignoreCase = true)) "UnetLoaderGGUF" else "UNETLoader")
                put("inputs", buildJsonObject { put("unet_name", model); if (!model.endsWith(".gguf", ignoreCase = true)) put("weight_dtype", "default") })
            }
            nodes["2"] = buildJsonObject {
                put("class_type", "CLIPLoader")
                put("inputs", buildJsonObject { put("clip_name", cfg.clip.trim()); put("type", if (preset.kind == ComfyPresetKind.COMIC) "qwen_image" else "flux") })
            }
            nodes["3"] = buildJsonObject { put("class_type", "VAELoader"); put("inputs", buildJsonObject { put("vae_name", cfg.vae.trim()) }) }
            modelRef = buildJsonArray { add("1"); add(0) }
            clipRef = buildJsonArray { add("2"); add(0) }
            vaeRef = buildJsonArray { add("3"); add(0) }
        } else {
            nodes["1"] = buildJsonObject { put("class_type", "CheckpointLoaderSimple"); put("inputs", buildJsonObject { put("ckpt_name", model) }) }
            modelRef = buildJsonArray { add("1"); add(0) }
            clipRef = buildJsonArray { add("1"); add(1) }
            vaeRef = if (cfg.vae.isNotBlank()) {
                nodes["3"] = buildJsonObject { put("class_type", "VAELoader"); put("inputs", buildJsonObject { put("vae_name", cfg.vae.trim()) }) }
                buildJsonArray { add("3"); add(0) }
            } else buildJsonArray { add("1"); add(2) }
        }
        if (cfg.lora.isNotBlank()) {
            nodes["4"] = buildJsonObject {
                put("class_type", if (isUnet) "LoraLoaderModelOnly" else "LoraLoader")
                put("inputs", buildJsonObject {
                    put("model", modelRef)
                    if (!isUnet) put("clip", clipRef)
                    put("lora_name", cfg.lora.trim())
                    put("strength_model", cfg.loraStrength)
                    if (!isUnet) put("strength_clip", cfg.loraStrength)
                })
            }
            modelRef = buildJsonArray { add("4"); add(0) }
            if (!isUnet) clipRef = buildJsonArray { add("4"); add(1) }
        }
        nodes["5"] = buildJsonObject { put("class_type", "CLIPTextEncode"); put("inputs", buildJsonObject { put("text", prompt); put("clip", clipRef) }) }
        nodes["6"] = buildJsonObject { put("class_type", "CLIPTextEncode"); put("inputs", buildJsonObject { put("text", negative); put("clip", clipRef) }) }
        nodes["7"] = buildJsonObject {
            put("class_type", if (isUnet) "EmptySD3LatentImage" else "EmptyLatentImage")
            put("inputs", buildJsonObject { put("width", width); put("height", height); put("batch_size", 1) })
        }
        nodes["8"] = buildJsonObject {
            put("class_type", "KSampler")
            put("inputs", buildJsonObject {
                put("seed", seed); put("steps", cfg.steps.coerceAtLeast(1)); put("cfg", cfg.cfg)
                put("sampler_name", cfg.sampler.ifBlank { "euler" }); put("scheduler", cfg.scheduler.ifBlank { "normal" })
                put("denoise", 1.0); put("model", modelRef)
                put("positive", buildJsonArray { add("5"); add(0) })
                put("negative", buildJsonArray { add("6"); add(0) })
                put("latent_image", buildJsonArray { add("7"); add(0) })
            })
        }
        nodes["9"] = buildJsonObject {
            put("class_type", "VAEDecode")
            put("inputs", buildJsonObject { put("samples", buildJsonArray { add("8"); add(0) }); put("vae", vaeRef) })
        }
        nodes["10"] = buildJsonObject {
            put("class_type", "SaveImage")
            put("inputs", buildJsonObject { put("filename_prefix", "stmini"); put("images", buildJsonArray { add("9"); add(0) }) })
        }
        return JsonObject(nodes).toString()
    }

    private fun naiDefaultQualityTags(model: String): String = when {
        model.startsWith("nai-diffusion-5") -> "very aesthetic, masterpiece, no text"
        model == "nai-diffusion-4-5-curated" -> "location, masterpiece, no text, -0.8::feet::, rating:general"
        model.startsWith("nai-diffusion-4-5") -> "location, very aesthetic, masterpiece, no text"
        model.startsWith("nai-diffusion-4") -> "no text, best quality, very aesthetic, absurdres"
        else -> "best quality, amazing quality, very aesthetic, absurdres"
    }

    private fun naiDefaultUndesired(model: String): String = when {
        model == "nai-diffusion-5-full" -> "lowres, artistic error, film grain, scan artifacts, worst quality, bad quality, jpeg artifacts, very displeasing, chromatic aberration, dithering, halftone, screentone, multiple views, logo, too many watermarks, negative space, blank page, text, watermark, signature, username, artist name, bad anatomy, bad hands, bad feet, extra digits, fewer digits, extra fingers, fused fingers, extra limbs, missing limbs, long neck, blurry, poorly drawn, unfinished, plastic skin, waxy skin, oversaturated, washed out"
        model.startsWith("nai-diffusion-4-5") || model.startsWith("nai-diffusion-5") -> "lowres, artistic error, film grain, scan artifacts, worst quality, bad quality, jpeg artifacts, very displeasing, chromatic aberration, dithering, halftone, screentone, multiple views, logo, too many watermarks, negative space, blank page"
        else -> "blurry, lowres, error, film grain, scan artifacts, worst quality, bad quality, jpeg artifacts, very displeasing, chromatic aberration, multiple views, logo, too many watermarks, white blank page, blank page"
    }

    fun renderWorkflowTemplate(raw: String, prompt: String, negative: String, seed: Long, width: Int, height: Int, nl: String = ""): String {
        fun replace(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapValues { replace(it.value) })
            is JsonArray -> JsonArray(element.map(::replace))
            is JsonPrimitive -> {
                val value = element.contentOrNull
                when (value) {
                    "%seed%" -> JsonPrimitive(seed); "%width%" -> JsonPrimitive(width); "%height%" -> JsonPrimitive(height)
                    else -> JsonPrimitive((value ?: "").replace("%prompt%", prompt).replace("%negative_prompt%", negative).replace("%nl%", nl).replace("%seed%", seed.toString()).replace("%width%", width.toString()).replace("%height%", height.toString()))
                }
            }
        }
        return replace(Json.parseToJsonElement(raw)).toString()
    }

    /** Port of mossLayout.ts buildMossPrompt / toAbsCentralized. */
    fun buildMossPrompt(layout: ComicLayout, width: Int, height: Int, prefix: String = ""): String {
        val caption = listOf(prefix.trim(), layout.summary.trim()).filter(String::isNotEmpty).joinToString(", ")
        if (layout.items.isEmpty()) return caption
        val cols = if (layout.cols > 0) layout.cols.coerceIn(1, 8) else 2
        val rows = if (layout.rows > 0) layout.rows.coerceIn(1, 8) else ((layout.items.size + cols - 1) / cols).coerceAtLeast(1)
        val items = buildJsonArray {
            layout.items.forEachIndexed { index, item ->
                val box = if (item.bbox.size == 4) item.bbox else listOf(
                    (index / cols) * 1000 / rows, (index % cols) * 1000 / cols,
                    (index / cols + 1) * 1000 / rows, (index % cols + 1) * 1000 / cols,
                )
                val y0 = minOf(box[0], box[2]); val y1 = maxOf(box[0], box[2])
                val x0 = minOf(box[1], box[3]); val x1 = maxOf(box[1], box[3])
                val halfH = height / 2; val halfW = width / 2
                add(buildJsonObject {
                    put("label", item.label.ifBlank { "panel" }); put("caption", item.caption.ifBlank { item.prompt })
                    if (item.prompt.isNotBlank() && item.caption.isNotBlank()) put("prompt", item.prompt)
                    if (item.weight != 1.0) put("weight", item.weight)
                    if (item.label == "text") put("text", item.text)
                    put("bbox", buildJsonArray { add(kotlin.math.floor(y0 * height / 1000.0).toInt() - halfH); add(kotlin.math.floor(x0 * width / 1000.0).toInt() - halfW); add(kotlin.math.ceil(y1 * height / 1000.0).toInt() - halfH); add(kotlin.math.ceil(x1 * width / 1000.0).toInt() - halfW) })
                })
            }
        }
        return buildJsonObject { put("summary", buildJsonObject { put("caption", caption) }); put("items", items); put("bbox_coord_space", "abs_centralized"); put("bbox_format", "yxyx") }.toString()
    }

    private fun charCaption(tag: String) = buildJsonObject { put("char_caption", tag); put("centers", buildJsonArray { add(buildJsonObject { put("x", 0.5); put("y", 0.5) }) }) }
    private fun refStrength(ref: PreciseRef) = ref.active.strength
    private data class PreciseRef(val item: NaiPreciseRefItem, val active: NaiPreciseRefConfig, val bytes: ByteArray, val caption: String)
    private fun vibeModelKey(model: String) = when {
        model.contains("nai-diffusion-5-full") -> "v5full"; model.contains("nai-diffusion-5-curated") -> "v5curated"
        model.contains("4-5-curated") -> "v4-5curated"; model.contains("4-5-full") -> "v4-5full"
        else -> "v4-5full"
    }
    private suspend fun Semaphore.acquireCancellable() {
        while (!tryAcquire()) { kotlinx.coroutines.currentCoroutineContext().ensureActive(); delay(25) }
    }
    private fun endpointUrl(base: String, path: String) = "${base.trim().trimEnd('/')}/${path.trimStart('/')}"
    private fun naiEndpoint(base: String, path: String): String {
        val clean = base.trim().trimEnd('/')
        val suffix = "ai/${path.trimStart('/')}"
        return if (clean.endsWith("/$suffix") || clean.endsWith("/${path.trimStart('/')}")) clean else "$clean/$suffix"
    }
    private fun readError(input: java.io.InputStream?): String = input?.use { stream ->
        val buffer = ByteArray(1024); val out = ByteArrayOutputStream()
        while (out.size() < 4096) { val n = stream.read(buffer, 0, minOf(buffer.size, 4096 - out.size())); if (n < 0) break; out.write(buffer, 0, n) }
        out.toString(Charsets.UTF_8.name()).take(500)
    }.orEmpty()
    private fun readLimited(input: java.io.InputStream, maxBytes: Int = MAX_IMAGE): ByteArray = input.use { stream ->
        val out = ByteArrayOutputStream(); val buffer = ByteArray(8192)
        while (true) { val n = stream.read(buffer); if (n < 0) break; if (out.size() + n > maxBytes) throw IOException("Image response exceeds size limit"); out.write(buffer, 0, n) }
        out.toByteArray()
    }
    private fun unzipFirst(zip: ByteArray): GeneratedImage = ZipInputStream(zip.inputStream()).use { input ->
        while (true) { val entry = input.nextEntry ?: break; if (!entry.isDirectory) {
            val bytes = readLimited(input)
            return@use GeneratedImage(bytes, if (entry.name.endsWith(".jpg", true)) "image/jpeg" else "image/png")
        } }
        throw IOException("NovelAI ZIP contains no image")
    }
    private fun retryDelay(header: String?, attempt: Int): Long {
        val millis = header?.trim()?.toLongOrNull()?.times(1000)
        val date = if (millis == null) runCatching { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis() }.getOrNull() else null
        return (millis ?: date ?: (500L shl attempt)).coerceIn(0, 30_000)
    }
    private fun fail(message: String, status: Int? = null) = DomainResult.Err(DomainError.LlmFailure(LlmErrorCode.PROVIDER_ERROR, status, false, false, message))

    companion object { const val MAX_IMAGE = 32 * 1024 * 1024; private val MAX_WEBUI_JSON_BYTES = MAX_IMAGE + MAX_IMAGE / 2; private const val MAX_ATTEMPTS = 3; private val JSON = "application/json".toMediaType() }
}
