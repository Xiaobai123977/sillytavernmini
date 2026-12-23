package com.stmini.core.llm

import com.stmini.core.model.*

object ModelCapabilityResolver {
    fun resolve(protocol: ProviderKind, wireMode: OpenAiWireMode?, model: RemoteModelInfo?, overrides: ModelCapabilities): ResolvedModelCapabilities {
        val vision = overrides.visionOverride ?: (model?.vision ?: false)
        val catalogPdf = overrides.pdfOverride ?: (model?.pdf ?: false)
        val pdfProtocolAllowed = when (protocol) {
            ProviderKind.OPENAI_COMPATIBLE -> wireMode == OpenAiWireMode.CHAT_COMPLETIONS || wireMode == OpenAiWireMode.RESPONSES
            ProviderKind.ANTHROPIC, ProviderKind.GEMINI -> true
        }
        return ResolvedModelCapabilities(vision = vision, pdf = catalogPdf && pdfProtocolAllowed)
    }

    fun resolve(protocol: ProviderKind, wireMode: OpenAiWireMode?, modelId: String, providerHint: String, registry: ModelCatalogRegistry, overrides: ModelCapabilities = ModelCapabilities()): ResolvedModelCapabilities =
        resolve(protocol, wireMode, registry.lookup(providerHint, modelId), overrides)
}
