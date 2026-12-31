package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.registry.ModelRegistry
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Nullable fields distinguish an omitted capability from an explicit negative answer. */
@Serializable
data class ModelCapabilities(
    val input: List<Modality>? = null,
    val output: List<Modality>? = null,
    val context: Int? = null,
    val tools: Boolean? = null,
    val reasoning: Boolean? = null,
    val efforts: List<ReasoningLevel>? = null,
    val toggle: Boolean? = null,
    val budget: Boolean? = null,
) {
    fun fallback(other: ModelCapabilities) = ModelCapabilities(
        input ?: other.input, output ?: other.output, context ?: other.context,
        tools ?: other.tools, reasoning ?: other.reasoning, efforts ?: other.efforts,
        toggle ?: other.toggle, budget ?: other.budget,
    )
}

private fun JsonObject.strings(key: String): List<String>? = (get(key) as? JsonArray)?.mapNotNull {
    ((it as? JsonObject)?.get("effort") as? JsonPrimitive ?: it as? JsonPrimitive)?.contentOrNull?.lowercase()
}

private fun JsonObject.flag(vararg keys: String): Boolean? = keys.firstNotNullOfOrNull { key ->
    val value = get(key)
    (value as? JsonPrimitive)?.booleanOrNull ?: ((value as? JsonObject)?.get("supported") as? JsonPrimitive)?.booleanOrNull
}

internal fun List<String>.modalities() = Modality.entries.filter { it.name.lowercase() in this }.ifEmpty { null }

internal fun List<String>.effortLevels() = ReasoningLevel.entries.filter { it.effort in this && it != ReasoningLevel.AUTO }

/** Accept partial OpenAI-compatible, OpenRouter, DeepSeek, Google and Anthropic /models rows. */
fun JsonObject.modelCapabilities(): ModelCapabilities {
    val arch = this["architecture"] as? JsonObject
    val modalities = this["modalities"] as? JsonObject
    val caps = this["capabilities"] as? JsonObject
    val parameters = strings("supported_parameters")
    val effort = (this["effort"] ?: caps?.get("effort")) as? JsonObject
    val levels = effort?.strings("supported_levels") ?: strings("supported_reasoning_levels")
        ?: strings("reasoning_efforts") ?: strings("supported_reasoning_efforts")
        ?: effort?.keys?.filter { effort.flag(it) == true && it != "supported" }?.takeIf { it.isNotEmpty() }
    val thinking = caps?.get("thinking") as? JsonObject
    val reasoning = flag("reasoning", "supports_reasoning", "thinking", "supportsThinking") ?: caps?.flag("reasoning", "thinking")
        ?: levels?.let { it.isNotEmpty() } ?: parameters?.let { "reasoning" in it || "reasoning_effort" in it || "include_reasoning" in it }
    return ModelCapabilities(
        input = (strings("input_modalities") ?: arch?.strings("input_modalities") ?: modalities?.strings("input"))?.modalities()
            ?: (flag("supportsImages") ?: caps?.flag("image_input"))?.let { if (it) listOf(Modality.TEXT, Modality.IMAGE) else listOf(Modality.TEXT) },
        output = (strings("output_modalities") ?: arch?.strings("output_modalities") ?: modalities?.strings("output"))?.modalities(),
        context = listOf("context_window", "max_context_window", "context_length", "max_input_tokens", "inputTokenLimit", "max_context_length")
            .firstNotNullOfOrNull { (get(it) as? JsonPrimitive)?.intOrNull?.takeIf { n -> n > 0 } },
        tools = flag("tool_call", "supports_tools", "supports_tool_calls") ?: caps?.flag("tools", "tool_call", "tool_use")
            ?: parameters?.let { "tools" in it || "tool_choice" in it },
        reasoning = reasoning,
        efforts = levels?.effortLevels() ?: if (caps?.flag("effort") == false) emptyList() else null,
        toggle = flag("supports_thinking_toggle") ?: (thinking?.get("types") as? JsonObject)?.flag("disabled"),
    )
}

internal fun ProviderSetting.endpoint(): String? = when (this) {
    is ProviderSetting.OpenAI -> baseUrl
    is ProviderSetting.Google -> baseUrl
    is ProviderSetting.Claude -> baseUrl
    is ProviderSetting.GeminiOAuth -> "https://generativelanguage.googleapis.com"
    is ProviderSetting.Grok -> "https://api.x.ai/v1"
    is ProviderSetting.Codex -> "https://chatgpt.com/backend-api/codex"
    else -> null
}?.toHttpUrlOrNull()?.let { it.host + (if (it.port == 443) "" else ":${it.port}") + it.encodedPath.trimEnd('/') }

/** Scope cached provider declarations to the endpoint and model that advertised them. */
private fun ProviderSetting.scopeFor(id: String) = "${endpoint() ?: this.id}:$id"

@Serializable
data class ManualModelCapabilities(
    val scope: String,
    val context: Int? = null,
    val reasoning: Boolean? = null,
    val efforts: List<ReasoningLevel> = emptyList(),
    // Settings may persist an already resolved Model. Keep the original fallback separately
    // so switching back to automatic can never promote a manual value to a provider default.
    val automatic: ModelCapabilities = ModelCapabilities(),
)

private fun ProviderSetting.manualScope(id: String): String {
    val protocol = when (this) {
        is ProviderSetting.OpenAI -> if (useResponseApi) "responses" else "chat"
        // Both OAuth providers pass an equivalent OpenAI setting to the Responses encoder.
        is ProviderSetting.Codex, is ProviderSetting.Grok -> "responses"
        is ProviderSetting.Claude -> "claude"
        is ProviderSetting.Google -> "google"
        else -> "native"
    }
    return "${this.id}:$protocol:${scopeFor(id)}"
}

fun Model.manualMatches(provider: ProviderSetting): Boolean =
    manualCapabilities?.scope == provider.manualScope(modelId)

fun Model.automaticCapabilities(): Model {
    val override = manualCapabilities ?: return this
    val base = override.automatic
    return copy(
        manualCapabilities = null,
        contextLength = if (override.context != null) base.context else contextLength,
        abilities = when {
            override.reasoning == null -> abilities
            base.reasoning == true -> (abilities + ModelAbility.REASONING).distinct()
            else -> abilities - ModelAbility.REASONING
        },
        supportedReasoningLevels = if (override.reasoning == null) supportedReasoningLevels else base.efforts.orEmpty(),
    )
}

fun Model.withManualCapabilities(
    provider: ProviderSetting,
    context: Int?,
    reasoning: Boolean?,
    efforts: List<ReasoningLevel>,
): Model {
    require(context == null || context > 0)
    val base = automaticCapabilities()
    if (context == null && reasoning == null) return base.resolveCapabilities(provider)
    val manual = ManualModelCapabilities(
        scope = provider.manualScope(modelId), context = context, reasoning = reasoning,
        efforts = if (reasoning == true) efforts.distinct() - ReasoningLevel.AUTO else emptyList(),
        automatic = ModelCapabilities(
            context = base.contextLength, reasoning = ModelAbility.REASONING in base.abilities,
            efforts = base.supportedReasoningLevels,
        ),
    )
    return base.copy(manualCapabilities = manual).resolveCapabilities(provider)
}

fun Model.discovered(provider: ProviderSetting, row: JsonObject): Model =
    discovered(provider, row.modelCapabilities())

fun Model.discovered(provider: ProviderSetting, capabilities: ModelCapabilities): Model = copy(
    advertised = capabilities,
    capabilityScope = provider.scopeFor(modelId),
).resolveCapabilities(provider, newModel = true)

/** Refresh only metadata for selected entries. Do not replace UUIDs, names, custom parameters or order. */
fun ProviderSetting.refreshAdvertisedModels(remote: List<Model>): ProviderSetting {
    val byId = remote.filter { it.advertised != null }.associateBy { it.modelId }
    if (byId.isEmpty()) return this
    val refreshed = models.map { saved ->
        val incoming = byId[saved.modelId]
        if (incoming == null || saved.providerOverwrite != null) saved else saved.copy(
            advertised = incoming.advertised,
            capabilityScope = incoming.capabilityScope,
            supportedReasoningLevels = incoming.supportedReasoningLevels,
        ).resolveCapabilities(this)
    }
    return if (refreshed == models) this else copyProvider(models = refreshed)
}

fun Model.resolveCapabilities(provider: ProviderSetting, newModel: Boolean = false): Model {
    manualCapabilities?.let { manual ->
        val base = automaticCapabilities().resolveCapabilities(provider, newModel)
        if (!manualMatches(provider)) return base.copy(manualCapabilities = manual)
        return base.copy(
            manualCapabilities = manual,
            contextLength = manual.context?.takeIf { it > 0 } ?: base.contextLength,
            abilities = when (manual.reasoning) {
                null -> base.abilities
                false -> base.abilities - ModelAbility.REASONING
                true -> (base.abilities + ModelAbility.REASONING).distinct()
            },
            supportedReasoningLevels = when (manual.reasoning) {
                null -> base.supportedReasoningLevels
                false -> emptyList()
                true -> manual.efforts - ReasoningLevel.AUTO
            },
        )
    }
    val scope = provider.scopeFor(modelId)
    val sameSource = capabilityScope == null || capabilityScope == scope
    val reported = advertised.takeIf { sameSource }
    val catalog = ModelsDevCatalog.lookup(provider, modelId)
    val features = (reported ?: ModelCapabilities()).fallback(catalog ?: ModelCapabilities())
    val registry = (newModel || !sameSource) && type == ModelType.CHAT
    val defaults = if (registry && (abilities.isEmpty() || !sameSource)) ModelRegistry.MODEL_ABILITIES.getData(modelId) else abilities
    val resolvedAbilities = ModelAbility.entries.filter {
        when (it) {
            ModelAbility.TOOL -> features.tools ?: (it in defaults)
            ModelAbility.REASONING -> features.reasoning ?: (it in defaults)
        }
    }
    val levels = if (sameSource && supportedReasoningLevels.isNotEmpty() &&
        ((reported == null && capabilityScope == null) || (catalog == null && reported?.efforts == null))) {
        supportedReasoningLevels
    } else features.levels(provider)
    return copy(
        inputModalities = features.input ?: if (registry) ModelRegistry.MODEL_INPUT_MODALITIES.getData(modelId) else inputModalities,
        outputModalities = features.output ?: if (registry) ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(modelId) else outputModalities,
        abilities = resolvedAbilities,
        contextLength = features.context ?: if (registry) ModelRegistry.MODEL_CONTEXT_LENGTH.getData(modelId) else contextLength,
        supportedReasoningLevels = levels.takeIf { ModelAbility.REASONING in resolvedAbilities }.orEmpty(),
        advertised = reported,
        capabilityScope = scope,
    )
}

private fun ModelCapabilities.levels(provider: ProviderSetting): List<ReasoningLevel> = buildList {
    val host = provider.endpoint()?.substringBefore('/')
    val encodesToggle = provider is ProviderSetting.Google || provider is ProviderSetting.Claude ||
        provider is ProviderSetting.GeminiOAuth || host in thinkingToggleHosts
    if ((toggle == true && encodesToggle) || (host == "api.deepseek.com" && toggle != false)) {
        add(ReasoningLevel.OFF)
    }
    addAll(efforts.orEmpty().filterNot { it == ReasoningLevel.OFF && toggle == false })
}.distinct()

private val thinkingToggleHosts = setOf(
    "api.deepseek.com", "api.moonshot.cn", "api.siliconflow.cn", "dashscope.aliyuncs.com",
    "ark.cn-beijing.volces.com", "chat.intern-ai.org.cn", "aiping.cn", "open.bigmodel.cn",
    "api.xiaomimimo.com", "token-plan-cn.xiaomimimo.com",
)

/** Shared by the picker, settings migration and the final request builders. Unknown means automatic. */
fun Model.reasoningOptions(provider: ProviderSetting?): List<ReasoningLevel> {
    if (ModelAbility.REASONING !in abilities) return emptyList()
    if (manualCapabilities != null && (provider == null || !manualMatches(provider))) {
        return if (provider == null) emptyList() else automaticCapabilities().resolveCapabilities(provider).reasoningOptions(provider)
    }
    val matches = capabilityScope == null || provider?.scopeFor(modelId) == capabilityScope
    val levels = when {
        manualCapabilities?.reasoning != null -> supportedReasoningLevels
        matches && (supportedReasoningLevels.isNotEmpty() || advertised?.efforts != null) -> supportedReasoningLevels
        provider == null -> emptyList()
        else -> ModelsDevCatalog.lookup(provider, modelId)?.levels(provider).orEmpty()
    }
    if (provider is ProviderSetting.AICore || provider is ProviderSetting.LiteRtLocal) return emptyList()
    if (provider is ProviderSetting.LlamaCppLocal) {
        return listOf(ReasoningLevel.OFF, ReasoningLevel.AUTO).filter { it == ReasoningLevel.AUTO || it in levels }
    }
    if (provider is ProviderSetting.OpenAI && !provider.useResponseApi) {
        val host = provider.endpoint()?.substringBefore('/')
        if (host == "api.mistral.ai") return emptyList()
        if (host != "api.deepseek.com" && host in thinkingToggleHosts) {
            return listOf(ReasoningLevel.OFF, ReasoningLevel.AUTO).filter { it == ReasoningLevel.AUTO || it in levels }
        }
    }
    return ReasoningLevel.entries.filter { it == ReasoningLevel.AUTO || it in levels }
}

fun Model.safeReasoning(provider: ProviderSetting?, requested: ReasoningLevel): ReasoningLevel =
    requested.takeIf { it in reasoningOptions(provider) } ?: ReasoningLevel.AUTO

/** Reject an invalid explicit override locally; never send it or retry a charged request. */
internal fun JsonObject.checkReasoningOverrides(model: Model, provider: ProviderSetting?): JsonObject {
    val allowed = model.reasoningOptions(provider).filterNot { it == ReasoningLevel.AUTO }.map { it.effort }
    val requested = listOfNotNull(this["reasoning_effort"], (this["reasoning"] as? JsonObject)?.get("effort"),
        (this["output_config"] as? JsonObject)?.get("effort"))
    require(requested.all { (it as? JsonPrimitive)?.contentOrNull in allowed }) {
        "Unsupported reasoning effort for ${model.modelId}. Check the model's custom request body."
    }
    return this
}
