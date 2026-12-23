package com.stmini.core.llm

import com.stmini.core.model.RemoteModelInfo

/** Small, deterministic offline subset used before models.dev is available. */
object BundledModelCatalog {
    data class Model(val name: String, val context: Int, val output: Int, val vision: Boolean = false, val pdf: Boolean = false, val reasoning: Boolean = false, val video: Boolean = false)
    data class Provider(val name: String, val api: String? = null, val models: Map<String, Model>)

    val providers: Map<String, Provider> = mapOf(
        "openai" to Provider("OpenAI", "https://api.openai.com/v1", mapOf(
            "gpt-4o" to Model("GPT-4o", 128000, 16384, true, true), "gpt-4o-mini" to Model("GPT-4o mini", 128000, 16384, true, true),
            "gpt-4.1" to Model("GPT-4.1", 1047576, 32768, true, true), "gpt-4.1-mini" to Model("GPT-4.1 mini", 1047576, 32768, true, true),
            "gpt-5" to Model("GPT-5", 400000, 128000, true, true, true), "gpt-5-mini" to Model("GPT-5 Mini", 400000, 128000, true, true, true),
            "gpt-5.1" to Model("GPT-5.1", 400000, 128000, true, true, true), "gpt-5.2" to Model("GPT-5.2", 400000, 128000, true, true, true),
            "o1" to Model("o1", 200000, 100000, true, false, true), "o3" to Model("o3", 200000, 100000, true, false, true),
            "o3-mini" to Model("o3-mini", 200000, 100000, false, false, true), "o4-mini" to Model("o4-mini", 200000, 100000, true, false, true),
            "gpt-4" to Model("GPT-4", 8192, 8192, true), "gpt-3.5-turbo" to Model("GPT-3.5 Turbo", 16385, 4096),
        )),
        "anthropic" to Provider("Anthropic", "https://api.anthropic.com", mapOf(
            "claude-3-5-sonnet-20241022" to Model("Claude 3.5 Sonnet", 200000, 8192, true, true),
            "claude-3-7-sonnet" to Model("Claude 3.7 Sonnet", 200000, 64000, true, true, true),
            "claude-sonnet-4-5" to Model("Claude Sonnet 4.5", 1000000, 64000, true, true, true),
            "claude-sonnet-4-6" to Model("Claude Sonnet 4.6", 1000000, 128000, true, true, true),
            "claude-opus-4-6" to Model("Claude Opus 4.6", 1000000, 128000, true, true, true),
            "claude-haiku-4-5" to Model("Claude Haiku 4.5", 200000, 64000, true, true, true),
        )),
        "google" to Provider("Google", "https://generativelanguage.googleapis.com", mapOf(
            "gemini-2.5-pro" to Model("Gemini 2.5 Pro", 1048576, 65536, true, true, true, true),
            "gemini-2.5-flash" to Model("Gemini 2.5 Flash", 1048576, 65536, true, true, true, true),
            "gemini-2.5-flash-lite" to Model("Gemini 2.5 Flash Lite", 1048576, 65536, true, true, true, true),
            "gemini-3-flash-preview" to Model("Gemini 3 Flash Preview", 1048576, 65536, true, true, true, true),
            "gemini-2.5-flash-image" to Model("Gemini 2.5 Flash Image", 32768, 32768, true),
        )),
        "deepseek" to Provider("DeepSeek", "https://api.deepseek.com", mapOf(
            "deepseek-chat" to Model("DeepSeek Chat", 163840, 16384), "deepseek-reasoner" to Model("DeepSeek Reasoner", 163840, 65536, reasoning = true),
        )),
        "openrouter" to Provider("OpenRouter", models = mapOf("openrouter/auto" to Model("Auto", 2000000, 2000000, true, reasoning = true))),
        "alibaba" to Provider("Alibaba", "https://dashscope.aliyuncs.com", mapOf("qwen-max" to Model("Qwen Max", 32768, 8192), "qwen-vl-max" to Model("Qwen VL Max", 32768, 8192, true))),
        "zhipuai" to Provider("Zhipu AI", models = mapOf("glm-4v" to Model("GLM-4V", 128000, 4096, true))),
        "moonshotai" to Provider("Moonshot AI", models = mapOf("kimi-latest" to Model("Kimi Latest", 128000, 8192))),
        "xai" to Provider("xAI", models = mapOf("grok-2-vision" to Model("Grok 2 Vision", 131072, 8192, true))),
        "siliconflow" to Provider("SiliconFlow", models = emptyMap()),
    )
}
