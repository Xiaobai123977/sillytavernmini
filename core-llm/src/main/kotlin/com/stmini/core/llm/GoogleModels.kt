package com.stmini.core.llm

import com.stmini.core.model.RemoteModelInfo
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

object GoogleModels {
    suspend fun fetch(modelsUrl: String, client: OkHttpClient = OkHttpClient()): List<RemoteModelInfo> {
        var next: String? = null
        val seen = HashSet<String>()
        val result = ArrayList<RemoteModelInfo>()
        do {
            val base = modelsUrl.toHttpUrlCompat().newBuilder().setQueryParameter("pageSize", "1000")
            next?.let { base.setQueryParameter("pageToken", it) }
            client.newCall(Request.Builder().url(base.build()).get().build()).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("Google AI Studio models endpoint returned ${response.code} ${response.message}".trim())
                val root = Json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
                val models = root["models"]?.jsonArray ?: throw IllegalStateException("invalid models field")
                models.forEach { item ->
                    val obj = item.jsonObject
                    if (obj["supportedGenerationMethods"]?.jsonArray?.any { it.jsonPrimitive.contentOrNull == "generateContent" } == true) {
                        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: throw IllegalStateException("invalid name")
                        result += RemoteModelInfo(name.removePrefix("models/"), name)
                    }
                }
                val token = root["nextPageToken"]?.jsonPrimitive?.contentOrNull
                if (token != null && token.isNotEmpty() && !seen.add(token)) throw IllegalStateException("repeated page token")
                next = token?.takeIf { it.isNotEmpty() }
            }
        } while (next != null)
        return result
    }
}

private fun String.toHttpUrlCompat() = this.toHttpUrl()
