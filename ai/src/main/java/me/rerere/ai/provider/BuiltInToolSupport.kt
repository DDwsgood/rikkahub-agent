package me.rerere.ai.provider

/**
 * Provider capability matrix for provider-executed built-in server tools.
 *
 * Keep this in sync with the actual serialization branches in each provider implementation:
 *  - GoogleProvider / GeminiOAuth (delegates request building to GoogleProvider): Search, UrlContext
 *  - ClaudeProvider: Search
 *  - ResponseAPI (OpenAI with useResponseApi): Search, ImageGeneration
 *  - ChatCompletions API / local providers / OAuth wrappers without explicit support: none
 *
 * The runtime request builder filters `Model.tools` through this set so unsupported stored
 * toggles can never be silently sent as unknown provider fields, and the settings UI uses the
 * same matrix so displayed capabilities match actual capabilities.
 */
fun ProviderSetting.supportedBuiltInTools(): Set<BuiltInTools> = when (this) {
    is ProviderSetting.Google -> setOf(BuiltInTools.Search, BuiltInTools.UrlContext)
    is ProviderSetting.GeminiOAuth -> setOf(BuiltInTools.Search, BuiltInTools.UrlContext)
    is ProviderSetting.Claude -> setOf(BuiltInTools.Search)
    is ProviderSetting.OpenAI -> if (useResponseApi) {
        setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration)
    } else {
        emptySet()
    }
    is ProviderSetting.Codex,
    is ProviderSetting.Grok,
    is ProviderSetting.AICore,
    is ProviderSetting.LiteRtLocal,
    is ProviderSetting.LlamaCppLocal,
    -> emptySet()
}

fun ProviderSetting.supportsBuiltInTool(tool: BuiltInTools): Boolean =
    tool in supportedBuiltInTools()

/**
 * Auxiliary requests (title/suggestion/compression/translation/OCR/connection tests) must not
 * carry provider server-side tool declarations: they are not interactive tool turns and must
 * never trigger remote search / image generation as a side effect of a background request.
 */
fun Model.withoutBuiltInTools(): Model =
    if (tools.isEmpty()) this else copy(tools = emptySet())
