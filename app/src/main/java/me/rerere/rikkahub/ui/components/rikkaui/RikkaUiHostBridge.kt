package me.rerere.rikkahub.ui.components.rikkaui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import kotlin.uuid.Uuid
import kotlinx.coroutines.channels.Channel
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.getActivity
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Host callbacks injected from ChatPage (or standalone viewers) so `rikka-ui` cards can
 * participate in the Agentic loop (`reply`, micro-repair, `<query artifact="..." />`).
 */
internal data class RikkaUiHostCallbacks(
    val onReplyDraft: ((String) -> Unit)? = null,
    val onReplyImmediate: ((String) -> Unit)? = null,
    val onRepairRequest: ((String) -> Unit)? = null,
    val conversationId: Uuid? = null,
)

internal val LocalRikkaUiHost = compositionLocalOf { RikkaUiHostCallbacks() }

/**
 * Lightweight namespace-isolated local KV store (<= 64 KB per key) and pinned micro-app registry
 * for `<state persist="scope_key" />` and the Drawer Pinned Widgets bar.
 */
internal class RikkaUiStateStore(
    filesDir: File,
    ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val kvDir = File(filesDir, "rikka_ui_kv")
    private val pinnedFile = File(filesDir, "rikka_ui_pinned_widgets.json")
    private val cache = ConcurrentHashMap<String, MutableStateFlow<Map<String, Any?>>>()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val _pinnedWidgets = MutableStateFlow<List<PinnedRikkaWidget>>(emptyList())
    val pinnedWidgets: StateFlow<List<PinnedRikkaWidget>> = _pinnedWidgets.asStateFlow()
    private val pending = ConcurrentHashMap<File, String>()
    private val deletions = ConcurrentLinkedQueue<Pair<String, String?>>()
    private val wakeWriter = Channel<Unit>(Channel.CONFLATED)

    init {
        ioScope.launch {
            val stored = loadPinnedSync()
            synchronized(this@RikkaUiStateStore) {
                val added = _pinnedWidgets.value
                _pinnedWidgets.value = (added + stored).distinctBy { it.id }.take(24)
                if (added.isNotEmpty()) persistPinnedAsync(_pinnedWidgets.value)
            }
            // One writer per store. New updates replace queued values for the same file.
            for (signal in wakeWriter) {
                while (true) {
                    val (conversation, message) = deletions.poll() ?: break
                    val prefix = RikkaUiDataBridge.storagePrefix(conversation, message)
                    synchronized(this@RikkaUiStateStore) {
                        cache.keys.removeAll { it.startsWith(prefix) }
                        pending.keys.removeAll { it.name.startsWith(prefix) }
                        val kept = _pinnedWidgets.value.filterNot {
                            it.conversationId == conversation &&
                                (message == null || it.surfaceKey?.startsWith("${message}_") == true)
                        }
                        if (kept.size != _pinnedWidgets.value.size) {
                            _pinnedWidgets.value = kept
                            persistPinnedAsync(kept)
                        }
                    }
                    kvDir.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
                }
                for (target in pending.keys) {
                    val text = pending.remove(target) ?: continue
                    runCatching {
                        target.parentFile?.mkdirs()
                        val tmp = File(target.parentFile, "${target.name}.tmp")
                        tmp.writeText(text, Charsets.UTF_8)
                        check(tmp.renameTo(target))
                    }.onFailure { android.util.Log.w("RikkaUi", "Could not persist widget data", it) }
                }
            }
        }
    }

    fun removeOwner(conversation: Uuid, message: Uuid? = null) {
        RikkaUiMemoryCache.removeOwner(conversation.toString(), message?.toString())
        deletions.add(conversation.toString() to message?.toString())
        wakeWriter.trySend(Unit)
    }

    private fun enqueue(file: File, text: String) {
        pending[file] = text
        wakeWriter.trySend(Unit)
    }

    suspend fun observePersisted(namespace: String, key: String): StateFlow<Map<String, Any?>> = withContext(Dispatchers.IO) {
        val id = RikkaUiDataBridge.storageFileName(namespace, key)
        cache[id]?.let { return@withContext it }
        val file = File(kvDir, id)
        val decoded = runCatching {
            // Older releases used a single opaque digest. Migrate on first use.
            val legacy = File(kvDir, "kv_${RikkaUiDataBridge.storageKey(namespace, key)}.json")
            if (!file.exists() && legacy.isFile) legacy.renameTo(file)
            val source = if (file.isFile) file else legacy
            if (source.isFile) RikkaUiDataBridge.decodeStateMap(source.readText(Charsets.UTF_8)) else null
        }.getOrNull().orEmpty()
        val flow = MutableStateFlow(decoded)
        cache.putIfAbsent(id, flow) ?: flow
    }

    @Synchronized
    fun savePersisted(namespace: String, key: String, values: Map<String, Any?>) {
        val id = RikkaUiDataBridge.storageFileName(namespace, key)
        val flow = cache[id] ?: return // Only mounted, restored scopes can write.
        val merged = flow.value + values
        val encoded = RikkaUiDataBridge.encodeStateMap(merged) ?: return
        flow.value = merged
        enqueue(File(kvDir, id), encoded)
    }

    @Synchronized
    fun pinWidget(widget: PinnedRikkaWidget) {
        val current = _pinnedWidgets.value.filterNot { it.id == widget.id }
        val updated = (listOf(widget) + current).take(24)
        _pinnedWidgets.value = updated
        persistPinnedAsync(updated)
    }

    @Synchronized
    fun unpinWidget(id: String) {
        val updated = _pinnedWidgets.value.filterNot { it.id == id }
        _pinnedWidgets.value = updated
        persistPinnedAsync(updated)
    }

    fun isPinned(id: String): Boolean = _pinnedWidgets.value.any { it.id == id }

    private fun loadPinnedSync(): List<PinnedRikkaWidget> {
        if (!pinnedFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(PinnedRikkaWidget.serializer()), pinnedFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun persistPinnedAsync(list: List<PinnedRikkaWidget>) {
        val encoded = runCatching {
            json.encodeToString(ListSerializer(PinnedRikkaWidget.serializer()), list)
        }.getOrNull() ?: return
        enqueue(pinnedFile, encoded)
    }

    companion object {
        @Volatile
        private var instance: RikkaUiStateStore? = null

        fun getInstance(context: Context): RikkaUiStateStore =
            instance ?: synchronized(this) {
                instance ?: RikkaUiStateStore(context.applicationContext.filesDir).also { instance = it }
            }
    }
}

internal suspend fun defaultQueryArtifact(viewer: Uuid, artifactId: String): Pair<String?, String?> {
    val repo = GlobalContext.getOrNull()?.getOrNull<TaskArtifactRepository>() ?: return null to null
    val sessions = GlobalContext.getOrNull()?.getOrNull<TaskSessionRepository>() ?: return null to null
    return repo.readWidgetText(artifactId, viewer, sessions)
}

/**
 * Launches safe, user-confirmed standard Android system intents (never silent background execution).
 */
internal fun launchRikkaIntent(context: Context, spec: RikkaUiIntentSpec): Boolean {
    return runCatching {
        val intent = when (spec) {
            is RikkaUiIntentSpec.Timer -> Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, spec.seconds)
                if (spec.title.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, spec.title)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            }
            is RikkaUiIntentSpec.Calendar -> Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, spec.title)
                spec.startMs?.let { putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it) }
                spec.endMs?.let { putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it) }
                spec.location?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
                spec.description?.let { putExtra(CalendarContract.Events.DESCRIPTION, it) }
                if (spec.allDay) putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true)
            }
            is RikkaUiIntentSpec.MapQuery -> {
                val uri = if (spec.lat != null && spec.lng != null) {
                    val q = spec.label?.takeIf { it.isNotBlank() } ?: spec.query
                    if (q.isNotBlank()) Uri.parse("geo:${spec.lat},${spec.lng}?q=${spec.lat},${spec.lng}(${Uri.encode(q)})")
                    else Uri.parse("geo:${spec.lat},${spec.lng}?q=${spec.lat},${spec.lng}")
                } else {
                    Uri.parse("geo:0,0?q=${Uri.encode(spec.query)}")
                }
                val geoIntent = Intent(Intent.ACTION_VIEW, uri)
                if (geoIntent.resolveActivity(context.packageManager) != null) {
                    geoIntent
                } else {
                    val webQuery = if (spec.lat != null && spec.lng != null) "${spec.lat},${spec.lng}" else spec.query
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=${Uri.encode(webQuery)}"))
                }
            }
            is RikkaUiIntentSpec.Share -> {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, spec.text)
                    spec.title?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
                }
                Intent.createChooser(send, spec.title)
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}

@Composable
internal fun CardExportPreview(bitmap: Bitmap, onDismiss: () -> Unit, onResult: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(bitmap) { mutableStateOf(false) }
    fun export(save: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            val ok = exportRikkaCardPng(context, bitmap, save)
            busy = false
            onResult(when {
                !ok -> R.string.rikka_ui_export_failed
                save -> R.string.image_preview_saved
                else -> R.string.rikka_ui_export_success
            })
            onDismiss()
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.rikka_ui_export_png)) },
        text = {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.rikka_ui_export_png),
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                contentScale = androidx.compose.ui.layout.ContentScale.FillWidth,
            )
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { export(false) }) { Text(stringResource(R.string.share)) } },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            TextButton(enabled = !busy, onClick = { export(true) }) { Text(stringResource(R.string.rikka_save_gallery)) }
        },
    )
}

private suspend fun exportRikkaCardPng(context: Context, bitmap: Bitmap, save: Boolean): Boolean {
    return try {
        val filename = "rikka-card-${System.currentTimeMillis()}.png"
        if (save) {
            val activity = context.getActivity() ?: return false
            return if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
                context.exportImage(activity, bitmap, filename)
            } else withContext(Dispatchers.IO) { context.exportImage(activity, bitmap, filename) }
        }
        val file = withContext(Dispatchers.IO) {
            val target = context.appTempFolder.resolve(filename)
            if (target.exists()) target.delete()
            FileOutputStream(target).use { fos ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 95, fos))
            }
            target
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(shareIntent, filename).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    } catch (_: Throwable) {
        false
    }
}

internal suspend fun exportRikkaTableCsv(
    context: Context,
    csvContent: String,
    filenamePrefix: String = "rikka-table",
): Boolean {
    if (csvContent.isBlank()) return false
    return runCatching {
        val safePrefix = filenamePrefix.replace(Regex("""[^a-zA-Z0-9_-]"""), "_").take(32).ifEmpty { "rikka-table" }
        val filename = "${safePrefix}-${System.currentTimeMillis()}.csv"
        val file = withContext(Dispatchers.IO) {
            val target = context.appTempFolder.resolve(filename)
            if (target.exists()) target.delete()
            target.writeText(csvContent, Charsets.UTF_8)
            target
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(shareIntent, filename).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)
}
