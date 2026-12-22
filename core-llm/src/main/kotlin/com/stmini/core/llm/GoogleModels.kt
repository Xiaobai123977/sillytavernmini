package com.stmini.core.llm

import com.stmini.core.model.RemoteModelInfo
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

object GoogleModels {
    class HttpFailureException(val statusCode: Int, message: String) : IOException(message)

    suspend fun fetch(
        modelsUrl: String,
        client: OkHttpClient = OkHttpClient(),
        headers: Headers = Headers.Builder().build(),
    ): List<RemoteModelInfo> {
        var next: String? = null
        val seen = HashSet<String>()
        val result = ArrayList<RemoteModelInfo>()
        do {
            val base = modelsUrl.toHttpUrlCompat().newBuilder().setQueryParameter("pageSize", "1000")
            next?.let { base.setQueryParameter("pageToken", it) }
            client.newCall(Request.Builder().url(base.build()).get().headers(headers).build()).execute().use { response ->
                if (!response.isSuccessful) throw HttpFailureException(response.code, "Google AI Studio models endpoint returned ${response.code} ${response.message}".trim())
                val root = Json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
                val models = root["models"]?.jsonArray ?: throw IllegalStateException("invalid models field")
                models.forEach { item ->
                    val obj = item.jsonObject
                    if (obj["supportedGenerationMethods"]?.jsonArray?.any { it.jsonPrimitive.contentOrNull == "generateContent" } == true) {
                        val nameElement = obj["name"]
                        if (nameElement !is JsonPrimitive || !nameElement.isString) throw IllegalStateException("invalid name")
                        val name = nameElement.content
                        result += RemoteModelInfo(name.removePrefix("models/"), name)
                    }
                }
                val token = root["nextPageToken"]?.let { tokenElement ->
                    val primitive = tokenElement as? JsonPrimitive
                    if (primitive == null || !primitive.isString) throw IllegalStateException("invalid nextPageToken")
                    primitive.content
                }
                if (token != null && token.isNotEmpty() && !seen.add(token)) throw IllegalStateException("repeated page token")
                next = token?.takeIf { it.isNotEmpty() }
            }
        } while (next != null)
        return result
    }
}

private fun String.toHttpUrlCompat() = this.toHttpUrl()
