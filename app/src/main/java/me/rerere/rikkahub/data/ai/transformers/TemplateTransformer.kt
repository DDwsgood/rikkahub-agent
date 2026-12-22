package me.rerere.rikkahub.data.ai.transformers

import android.util.Log
import io.pebbletemplates.pebble.PebbleEngine
import io.pebbletemplates.pebble.error.PebbleException
import io.pebbletemplates.pebble.loader.Loader
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.io.IOException
import java.io.InterruptedIOException
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import java.io.Writer
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.toJavaInstant

private const val TAG = "TemplateTransformer"

class TemplateTransformer(
    private val engine: PebbleEngine,
    private val settingsStore: SettingsStore
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (messages.none { !it.isSynthetic && it.parts.any { part -> part is UIMessagePart.Text } }) {
            return messages
        }
        val template = try {
            engine.getTemplate(ctx.assistant.id.toString())
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: PebbleException) {
            Log.w(TAG, "Invalid message template for assistant ${ctx.assistant.id}; keeping messages unchanged", e)
            return messages
        } catch (e: Exception) {
            Log.w(TAG, "Unable to load message template for assistant ${ctx.assistant.id}; keeping messages unchanged", e)
            return messages
        }
        // The circuit key tracks the exact template content: a timed-out template is skipped
        // until the user edits it (new content hash) or the process restarts.
        val templateContent = ctx.assistant.messageTemplate
        val circuitKey = "${ctx.assistant.id}:${templateContent.length}:${templateContent.hashCode()}"

        // Fixed zone + locale keep template rendering byte-identical across devices/timezone
        // changes so provider prompt caches remain warm. `createdAt` is a LocalDateTime whose
        // clock fields are preserved by interpreting it as UTC and formatting in UTC.
        val timeZone = TimeZone.UTC
        val zone = ZoneOffset.UTC
        val timeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.MEDIUM).withLocale(Locale.US)
        val dateFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.US)

        return messages.map { message ->
            if (message.isSynthetic) return@map message

            // 使用消息本身的发送时间而不是当前时间, 保证多次请求时渲染结果稳定, 不破坏 prompt 缓存
            val createdAt = message.createdAt.toInstant(timeZone).toJavaInstant()
            val zoned = createdAt.atZone(zone)
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            val rendered = renderTemplateSafely(
                                circuitKey = circuitKey,
                                message = part.text,
                                role = message.role.name.lowercase(Locale.ROOT),
                                time = timeFormatter.format(zoned),
                                date = dateFormatter.format(zoned),
                            ) { writer, variables ->
                                template.evaluate(writer, variables, Locale.US)
                            } ?: part.text
                            part.copy(text = rendered)
                        }

                        else -> part
                    }
                }
            )
        }
    }

    companion object {
        internal const val MAX_TEMPLATE_INPUT_CHARS = 16_000
        internal const val MAX_TEMPLATE_OUTPUT_CHARS = 64_000
    }
}

private class TemplateOutputLimitExceededException(maxChars: Int) :
    IOException("Template output exceeded $maxChars characters")

/**
 * Writer that lets a timed-out Pebble evaluation notice cancellation on its next write and
 * enforces the per-render output cap *while* Pebble writes, so a runaway template cannot
 * allocate unbounded memory before the post-render length check runs.
 */
private class InterruptibleStringWriter(private val maxChars: Int) : Writer() {
    private val delegate = StringWriter()
    private var written = 0

    private fun ensureNotInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("Template evaluation interrupted")
        }
    }

    private fun ensureCapacity(additionalChars: Int) {
        ensureNotInterrupted()
        if (additionalChars > maxChars - written) {
            throw TemplateOutputLimitExceededException(maxChars)
        }
    }

    override fun write(cbuf: CharArray, off: Int, len: Int) {
        ensureCapacity(len)
        delegate.write(cbuf, off, len)
        if (len > 0) written += len
    }

    override fun write(str: String) {
        ensureCapacity(str.length)
        delegate.write(str)
        if (str.isNotEmpty()) written += str.length
    }

    override fun write(str: String, off: Int, len: Int) {
        ensureCapacity(len)
        delegate.write(str, off, len)
        if (len > 0) written += len
    }

    override fun write(c: Int) {
        ensureCapacity(1)
        delegate.write(c)
        written += 1
    }

    override fun flush() {
        ensureNotInterrupted()
        delegate.flush()
    }

    override fun close() {
        delegate.close()
    }

    override fun toString(): String = delegate.toString()
}

internal sealed interface TemplateEvalOutcome<out T> {
    data class Completed<T>(val value: T) : TemplateEvalOutcome<T>
    data class Failed(val cause: Throwable) : TemplateEvalOutcome<Nothing>
    data object TimedOut : TemplateEvalOutcome<Nothing>
    data object Rejected : TemplateEvalOutcome<Nothing>
}

/**
 * Bounded, timeout-protected executor for user-supplied Pebble templates.
 *
 * Mirrors [SafeRegex]: a fixed daemon worker pool and bounded queue prevent runaway templates
 * from spawning unbounded threads, a timed-out template key is circuit-broken so it is not
 * queued again, and pool saturation fails safe (callers keep the original message text).
 * Cancellation interrupts the worker and the interruptible writer aborts output-producing
 * loops promptly; templates that ignore interrupts can occupy at most the fixed worker count.
 */
internal object BoundedTemplateExecutor {
    internal const val DEFAULT_TIMEOUT_MS = 500L
    internal const val WORKER_THREADS = 2
    internal const val MAX_QUEUED_TASKS = 64
    private const val CIRCUIT_CAPACITY = 256

    private val timedOutKeys = object : LinkedHashMap<String, Unit>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean =
            size > CIRCUIT_CAPACITY
    }
    private val circuitLock = Any()

    private val executor = ThreadPoolExecutor(
        WORKER_THREADS,
        WORKER_THREADS,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue<Runnable>(MAX_QUEUED_TASKS),
        ThreadFactory { runnable ->
            Thread(runnable, "rikka-pebble").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun <T> execute(
        key: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        block: () -> T,
    ): TemplateEvalOutcome<T> {
        synchronized(circuitLock) {
            if (timedOutKeys.containsKey(key)) return TemplateEvalOutcome.Rejected
        }
        val future = try {
            executor.submit(Callable<T> { block() })
        } catch (e: RejectedExecutionException) {
            logTemplateWarning("Template worker pool saturated; keeping original text", e)
            return TemplateEvalOutcome.Rejected
        }
        return try {
            TemplateEvalOutcome.Completed(
                future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            )
        } catch (_: TimeoutException) {
            future.cancel(true)
            markTimedOut(key)
            logTemplateWarning(
                "Template evaluation timed out after ${timeoutMs}ms; circuit-breaking template and keeping original text"
            )
            TemplateEvalOutcome.TimedOut
        } catch (e: ExecutionException) {
            TemplateEvalOutcome.Failed(e.cause ?: e)
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            TemplateEvalOutcome.Failed(e)
        }
    }

    private fun markTimedOut(key: String) {
        synchronized(circuitLock) {
            timedOutKeys[key] = Unit
        }
    }

    internal fun isCircuitOpenForTest(key: String): Boolean =
        synchronized(circuitLock) { timedOutKeys.containsKey(key) }

    internal fun poolThreadCountForTest(): Int = executor.poolSize

    internal fun resetForTest() {
        synchronized(circuitLock) { timedOutKeys.clear() }
    }
}

/**
 * Renders one message part through [BoundedTemplateExecutor] with input/output caps. Returns
 * null (caller keeps original text) for oversized input, timeout, circuit-open, saturated pool,
 * template exceptions, or oversized output.
 */
internal fun renderTemplateSafely(
    circuitKey: String,
    message: String,
    role: String,
    time: String,
    date: String,
    timeoutMs: Long = BoundedTemplateExecutor.DEFAULT_TIMEOUT_MS,
    maxInputChars: Int = TemplateTransformer.MAX_TEMPLATE_INPUT_CHARS,
    maxOutputChars: Int = TemplateTransformer.MAX_TEMPLATE_OUTPUT_CHARS,
    evaluate: (Writer, Map<String, Any>) -> Unit,
): String? {
    if (message.length > maxInputChars) return null
    val outputCap = maxOutputChars.coerceAtLeast(0)
    val writer = InterruptibleStringWriter(outputCap)
    val variables = mapOf(
        "message" to message,
        "role" to role,
        "time" to time,
        "date" to date,
    )
    val outcome = BoundedTemplateExecutor.execute(circuitKey, timeoutMs) {
        evaluate(writer, variables)
        writer.toString()
    }
    return when (outcome) {
        is TemplateEvalOutcome.Completed ->
            outcome.value.takeIf { it.length <= outputCap }
        is TemplateEvalOutcome.Failed -> {
            if (outcome.cause is TemplateOutputLimitExceededException) {
                logTemplateWarning("Template output exceeded $outputCap chars; keeping original text", outcome.cause)
            } else {
                logTemplateWarning("Template evaluation failed; keeping original text", outcome.cause)
            }
            null
        }
        TemplateEvalOutcome.TimedOut -> null
        TemplateEvalOutcome.Rejected -> null
    }
}

private fun logTemplateWarning(message: String, error: Throwable? = null) {
    runCatching {
        if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
    }
}

/**
 * Loader whose cache key includes the template content hash. Without the hash Pebble caches
 * the first compiled template forever, so editing the message template in Settings never took
 * effect until the process restarted.
 */
class AssistantTemplateLoader(private val settingsStore: SettingsStore) : Loader<String> {
    override fun getReader(cacheKey: String?): Reader? {
        val id = templateIdOf(cacheKey) ?: return null
        val content = settingsStore.settingsFlow.value.assistants
            .find { it.id.toString() == id }?.messageTemplate
            ?: return null
        return StringReader(content)
    }

    override fun setCharset(charset: String?) {}

    override fun setPrefix(prefix: String?) {}

    override fun setSuffix(suffix: String?) {}

    override fun resolveRelativePath(
        relativePath: String?,
        anchorPath: String?
    ): String? {
        return relativePath
    }

    override fun createCacheKey(templateName: String?): String? {
        val id = templateName ?: return null
        val content = settingsStore.settingsFlow.value.assistants
            .find { it.id.toString() == id }?.messageTemplate
            ?: return id
        return "$id:${content.hashCode()}"
    }

    override fun resourceExists(templateName: String?): Boolean {
        val id = templateIdOf(templateName) ?: return false
        return settingsStore.settingsFlow.value.assistants.any { it.id.toString() == id }
    }

    private fun templateIdOf(cacheKey: String?): String? =
        cacheKey?.substringBefore(':')?.takeIf { it.isNotBlank() }
}
