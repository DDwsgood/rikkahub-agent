package me.rerere.rikkahub.ui.pages.setting.bot

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.DraftTextState
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeVisualTransformation
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.pages.setting.McpValueError
import me.rerere.rikkahub.ui.pages.setting.validateMcpEnvEntries
import me.rerere.rikkahub.ui.pages.setting.validateMcpHeaderEntries
import me.rerere.rikkahub.ui.theme.LocalDarkMode

private val jsonLenient = Json {
    ignoreUnknownKeys = true
    isLenient = true
    prettyPrint = true
}

internal fun normalizeCustomHeaders(headers: List<CustomHeader>): List<CustomHeader> =
    headers.map { it.copy(name = it.name.trim()) }

internal fun validateCustomHeaders(headers: List<CustomHeader>): McpValueError? =
    validateMcpHeaderEntries(normalizeCustomHeaders(headers).map { it.name to it.value })

/**
 * Returns the normalized headers only when the whole list is valid; invalid drafts stay local
 * in the editor instead of being written to settings (where they would later break requests).
 */
internal fun prepareCustomHeadersForPersistence(headers: List<CustomHeader>): List<CustomHeader>? {
    val normalized = normalizeCustomHeaders(headers)
    return normalized.takeIf {
        validateMcpHeaderEntries(it.map { header -> header.name to header.value }) == null
    }
}

@Composable
fun CustomHeaders(
    headers: List<CustomHeader>,
    onUpdate: ((List<CustomHeader>) -> List<CustomHeader>) -> Unit,
) {
    var draft by remember { mutableStateOf(normalizeCustomHeaders(headers)) }
    var lastSeenHeaders by remember { mutableStateOf(headers) }
    LaunchedEffect(headers) {
        if (headers != lastSeenHeaders) {
            lastSeenHeaders = headers
            draft = normalizeCustomHeaders(headers)
        }
    }
    val headerError = validateCustomHeaders(draft)
    fun applyDraft(next: List<CustomHeader>) {
        val normalized = normalizeCustomHeaders(next)
        draft = normalized
        val persisted = prepareCustomHeadersForPersistence(normalized)
        if (persisted != null) {
            lastSeenHeaders = persisted
            onUpdate { persisted }
        }
    }
    Column(
        modifier = Modifier.padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(stringResource(R.string.assistant_page_custom_headers))
        Spacer(Modifier.height(8.dp))

        draft.forEachIndexed { index, header ->
            key(index) {
                CardGroup {
                    item(
                        supportingContent = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = header.name,
                                    onValueChange = { newName ->
                                        applyDraft(
                                            draft.mapIndexed { i, item ->
                                                if (i == index) item.copy(name = newName) else item
                                            }
                                        )
                                    },
                                    label = { Text(stringResource(R.string.assistant_page_header_name)) },
                                    isError = header.name.isBlank() || headerError != null,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = header.value,
                                    onValueChange = { newValue ->
                                        applyDraft(
                                            draft.mapIndexed { i, item ->
                                                if (i == index) item.copy(value = newValue) else item
                                            }
                                        )
                                    },
                                    label = { Text(stringResource(R.string.assistant_page_header_value)) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        },
                        trailingContent = {
                            IconButton(onClick = {
                                applyDraft(draft.filterIndexed { i, _ -> i != index })
                            }) {
                                Icon(
                                    HugeIcons.Delete01,
                                    contentDescription = stringResource(R.string.assistant_page_delete_header)
                                )
                            }
                        },
                        headlineContent = {},
                    )
                }
            }
        }
        if (headerError != null) {
            Text(
                text = stringResource(
                    when (headerError) {
                        McpValueError.BlankKey -> R.string.setting_mcp_editor_key_blank
                        McpValueError.DuplicateKey -> R.string.setting_mcp_editor_key_duplicate
                        McpValueError.InvalidHeaderName -> R.string.setting_mcp_editor_header_invalid
                        McpValueError.ControlCharacter -> R.string.setting_mcp_editor_control_char
                        McpValueError.TooManyEntries -> R.string.setting_mcp_editor_too_many
                    }
                ),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Button(
            onClick = { applyDraft(draft + CustomHeader("", "")) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.assistant_page_add_header))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.assistant_page_add_header))
        }
    }
}

@Composable
fun CustomBodies(
    customBodies: List<CustomBody>,
    onUpdate: ((List<CustomBody>) -> List<CustomBody>) -> Unit,
) {
    val context = LocalContext.current
    val bodyKeyError = validateMcpEnvEntries(customBodies.map { it.key.trim() to "" })
    Column(
        modifier = Modifier.padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(stringResource(R.string.assistant_page_custom_bodies))
        Spacer(Modifier.height(8.dp))

        customBodies.forEachIndexed { index, body ->
            key(index) {
                val externalText = jsonLenient.encodeToString(JsonElement.serializer(), body.value)
                var draft by remember {
                    mutableStateOf(DraftTextState(text = externalText, baseline = externalText))
                }
                var jsonParseError by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(externalText) {
                    val previousText = draft.text
                    val synced = draft.syncExternal(externalText)
                    if (synced.text != previousText) jsonParseError = null
                    draft = synced
                }

                CardGroup {
                    item(
                        supportingContent = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = body.key,
                                    onValueChange = { newKey ->
                                        onUpdate { latest ->
                                            latest.mapIndexed { i, item ->
                                                if (i == index) item.copy(key = newKey) else item
                                            }
                                        }
                                    },
                                    label = { Text(stringResource(R.string.assistant_page_body_key)) },
                                    isError = body.key.isBlank(),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = draft.text,
                                    onValueChange = { newString ->
                                        draft = draft.onEdit(newString)
                                        try {
                                            val newJsonValue = jsonLenient.parseToJsonElement(newString)
                                            onUpdate { latest ->
                                                latest.mapIndexed { i, item ->
                                                    if (i == index) item.copy(value = newJsonValue) else item
                                                }
                                            }
                                            jsonParseError = null
                                        } catch (e: Exception) {
                                            jsonParseError =
                                                context.getString(
                                                    R.string.assistant_page_invalid_json,
                                                    e.message?.take(100) ?: ""
                                                )
                                        }
                                    },
                                    label = { Text(stringResource(R.string.assistant_page_body_value)) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .onFocusChanged { state ->
                                            draft = draft.onFocusChanged(state.isFocused)
                                        },
                                    isError = jsonParseError != null,
                                    supportingText = {
                                        if (jsonParseError != null) {
                                            Text(jsonParseError!!)
                                        }
                                    },
                                    minLines = 3,
                                    maxLines = 5,
                                    visualTransformation = HighlightCodeVisualTransformation(
                                        language = "json",
                                        highlighter = LocalCodeHighlighter.current,
                                        darkMode = LocalDarkMode.current
                                    ),
                                    textStyle = LocalTextStyle.current.merge(fontFamily = JetbrainsMono),
                                )
                            }
                        },
                        trailingContent = {
                            IconButton(onClick = {
                                onUpdate { latest -> latest.filterIndexed { i, _ -> i != index } }
                            }) {
                                Icon(
                                    HugeIcons.Delete01,
                                    contentDescription = stringResource(R.string.assistant_page_delete_body)
                                )
                            }
                        },
                        headlineContent = {},
                    )
                }
            }
        }
        if (bodyKeyError != null) {
            Text(
                text = stringResource(
                    when (bodyKeyError) {
                        McpValueError.BlankKey -> R.string.setting_mcp_editor_key_blank
                        McpValueError.DuplicateKey -> R.string.setting_mcp_editor_key_duplicate
                        McpValueError.InvalidHeaderName -> R.string.setting_mcp_editor_header_invalid
                        McpValueError.ControlCharacter -> R.string.setting_mcp_editor_control_char
                        McpValueError.TooManyEntries -> R.string.setting_mcp_editor_too_many
                    }
                ),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Button(
            onClick = { onUpdate { latest -> latest + CustomBody("", JsonPrimitive("")) } },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.assistant_page_add_body))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.assistant_page_add_body))
        }
    }
}
