package me.rerere.rikkahub.data.ai.tools

import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.QuickJSContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Collator
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Base64
import java.util.Collections
import java.util.Currency
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val CODE_MODE_FETCH_BODY_LIMIT = 8 * 1024 * 1024
private const val CODE_MODE_FETCH_REQUEST_BODY_LIMIT = 1024 * 1024
internal const val CODE_MODE_MAX_TIMER_DELAY_MS = 60_000L
internal const val CODE_MODE_MAX_TIMERS = 64
internal const val CODE_MODE_FETCH_POLL_INTERVAL_MS = 10L
private val CODE_MODE_FETCH_REDIRECT_MODES = setOf("follow", "error", "manual")

private val standardLibraryJson = Json { ignoreUnknownKeys = true }
private val secureRandom = SecureRandom()
private val codeModeFetchClient by lazy {
    OkHttpClient.Builder().build().withEgressGuard()
}

/**
 * Per-execution lifecycle & security controller shared between [CodeModeTool] and
 * [CodeModeStandardLibrary]. Tracks the hard wall-clock deadline, cancellation state,
 * active OkHttp calls (so timeout/cancellation immediately aborts in-flight HTTP), and
 * whether `fetch()` is enabled & authorized for this execution.
 */
internal class CodeModeRuntimeControl(
    val deadlineMs: Long,
    val fetchEnabled: Boolean,
    val checkFetchApproval: () -> String? = { null },
    val onFetchRecorded: (method: String, url: String, ok: Boolean, error: String?) -> Unit = { _, _, _, _ -> },
    val onCancel: () -> Unit = {},
) {
    private val cancelled = AtomicBoolean(false)
    private val activeCalls = Collections.synchronizedSet(mutableSetOf<Call>())

    fun isCancelled(): Boolean = cancelled.get() || Thread.currentThread().isInterrupted

    fun remainingBudgetMs(): Long = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)

    fun registerCall(call: Call) {
        activeCalls.add(call)
        if (isCancelled()) {
            call.cancel()
        }
    }

    fun unregisterCall(call: Call) {
        activeCalls.remove(call)
    }

    fun cancel() {
        val first = cancelled.compareAndSet(false, true)
        val snapshot = synchronized(activeCalls) { activeCalls.toList() }
        snapshot.forEach { runCatching { it.cancel() } }
        if (first) {
            runCatching { onCancel() }
        }
    }
}

private fun codeModeError(message: String, errorName: String? = null): String = buildJsonObject {
    put("__cm_error", message)
    if (errorName != null) put("__cm_error_name", errorName)
}.toString()

/** Read no more than [limit] bytes. The extra probe distinguishes exact-size and oversized bodies. */
private fun readCodeModeBody(body: okio.BufferedSource, limit: Int): Pair<ByteArray, Boolean> {
    val output = ByteArrayOutputStream(minOf(limit, 32 * 1024))
    val buffer = ByteArray(16 * 1024)
    var remaining = limit.toLong() + 1
    body.inputStream().use { input ->
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) break
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
    return output.toByteArray().let { bytes ->
        if (bytes.size > limit) bytes.copyOf(limit) to true else bytes to false
    }
}

private class CodeModeFetchTimeoutException : Exception("The operation timed out")

private class PreparedCodeModeFetch(
    val request: Request,
    val client: OkHttpClient,
    val method: String,
    val recordedUrl: String,
    val redirectMode: String,
)

private fun prepareCodeModeFetch(
    rawRequest: String,
    runtime: CodeModeRuntimeControl?,
): PreparedCodeModeFetch {
    if (runtime != null) {
        if (runtime.isCancelled()) {
            throw InterruptedException("code_mode execution was cancelled or timed out")
        }
        if (!runtime.fetchEnabled) {
            throw SecurityException(
                "fetch_disabled: Network fetch() is disabled in this session. Enable web fetch tools first."
            )
        }
        runtime.checkFetchApproval()?.let { deniedReason ->
            throw SecurityException(deniedReason)
        }
    }

    val input = standardLibraryJson.parseToJsonElement(rawRequest).jsonObject
    val url = input["url"]?.jsonPrimitive?.contentOrNull?.trim()
        ?: throw IllegalArgumentException("fetch requires a URL")
    val parsedUrl = url.toHttpUrlOrNull()
        ?: throw IllegalArgumentException("fetch only supports absolute http:// and https:// URLs")
    if (hostIsBlockedLiteral(parsedUrl.host)) {
        throw SecurityException("blocked_private_address: ${parsedUrl.host}")
    }

    val method = (input["method"]?.jsonPrimitive?.contentOrNull ?: "GET").uppercase(Locale.US)
    require(method.matches(Regex("[A-Z]+"))) { "Invalid HTTP method" }
    val bodyText = input["body"]?.jsonPrimitive?.contentOrNull
    val bodyBytes = when {
        input["bodyBase64"] != null -> Base64.getDecoder().decode(
            input["bodyBase64"]!!.jsonPrimitive.content,
        )
        bodyText != null -> bodyText.toByteArray(Charsets.UTF_8)
        else -> null
    }
    require(bodyBytes == null || bodyBytes.size <= CODE_MODE_FETCH_REQUEST_BODY_LIMIT) {
        "fetch request body exceeds the 1 MiB limit"
    }
    require(bodyBytes == null || (method != "GET" && method != "HEAD")) {
        "$method requests cannot have a body"
    }

    val contentType = (input["headers"] as? JsonObject)?.entries
        ?.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
        ?.value?.jsonPrimitive?.contentOrNull?.toMediaTypeOrNull()
    val request = Request.Builder().url(parsedUrl).apply {
        (input["headers"] as? JsonObject)?.forEach { (name, value) ->
            value.jsonPrimitive.contentOrNull?.let { header(name, it) }
        }
        when {
            bodyBytes != null -> method(method, bodyBytes.toRequestBody(contentType))
            method in setOf("POST", "PUT", "PATCH") -> {
                method(method, ByteArray(0).toRequestBody(contentType))
            }
            else -> method(method, null)
        }
    }.build()

    val redirectMode = input["redirect"]?.jsonPrimitive?.contentOrNull ?: "follow"
    if (redirectMode !in CODE_MODE_FETCH_REDIRECT_MODES) {
        throw IllegalArgumentException("Invalid redirect mode: $redirectMode (expected follow, error, or manual)")
    }
    val requestedTimeoutMs = input["timeoutMs"]?.jsonPrimitive?.longOrNull
    val budgetMs = runtime?.remainingBudgetMs() ?: CODE_MODE_MAX_TIMER_DELAY_MS
    if (runtime != null && budgetMs <= 0L) {
        throw InterruptedException("code_mode execution exceeded timeout")
    }
    if (requestedTimeoutMs != null && requestedTimeoutMs <= 0L) {
        throw CodeModeFetchTimeoutException()
    }
    val effectiveTimeoutMs = (requestedTimeoutMs?.let { minOf(it, budgetMs) } ?: budgetMs)
        .coerceAtLeast(1L)

    val client = codeModeFetchClient.newBuilder()
        .callTimeout(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
        .apply {
            if (redirectMode != "follow") {
                followRedirects(false)
                followSslRedirects(false)
            }
        }
        .build()
    return PreparedCodeModeFetch(
        request = request,
        client = client,
        method = method,
        recordedUrl = parsedUrl.toString(),
        redirectMode = redirectMode,
    )
}

private fun encodeCodeModeFetchResponse(response: okhttp3.Response, bytes: ByteArray): String =
    buildJsonObject {
        put("status", response.code)
        put("statusText", response.message)
        put("url", response.request.url.toString())
        put("redirected", response.priorResponse != null)
        put("bodyBase64", Base64.getEncoder().encodeToString(bytes))
        put("headers", kotlinx.serialization.json.buildJsonArray {
            response.headers.toMultimap().toSortedMap(String.CASE_INSENSITIVE_ORDER)
                .forEach { (name, values) ->
                    values.forEach { value ->
                        add(kotlinx.serialization.json.buildJsonArray {
                            add(kotlinx.serialization.json.JsonPrimitive(name))
                            add(kotlinx.serialization.json.JsonPrimitive(value))
                        })
                    }
                }
        })
    }.toString()

private fun isCodeModeFetchTimeout(error: Throwable, runtime: CodeModeRuntimeControl?): Boolean {
    if (error is CodeModeFetchTimeoutException) return true
    val message = error.message ?: return false
    return error is java.io.InterruptedIOException &&
        (runtime?.isCancelled() != true) &&
        (message.contains("timeout", ignoreCase = true) || message.contains("canceled", ignoreCase = true))
}

/**
 * Execute the native half of CodeMode fetch synchronously (used by unit tests and any
 * non-JS caller). Only absolute HTTP(S) URLs are accepted and the guarded client rejects
 * private, loopback and link-local addresses on every redirect hop. When [runtime] is
 * supplied, enforces capability gating, approval checks, cancellation, and remaining
 * execution budget / `AbortSignal.timeout` deadlines.
 */
internal fun executeCodeModeFetch(
    rawRequest: String,
    runtime: CodeModeRuntimeControl? = null,
): String {
    var recordedMethod = "GET"
    var recordedUrl = ""
    return runCatching {
        val plan = prepareCodeModeFetch(rawRequest, runtime)
        recordedMethod = plan.method
        recordedUrl = plan.recordedUrl
        val call = plan.client.newCall(plan.request)
        runtime?.registerCall(call)
        try {
            call.execute().use { response ->
                if (plan.redirectMode == "error" && response.code in 300..399) {
                    throw IllegalStateException("fetch redirected while redirect mode was 'error'")
                }
                val (bytes, truncated) = response.body.source().let { source ->
                    readCodeModeBody(source, CODE_MODE_FETCH_BODY_LIMIT)
                }
                check(!truncated) { "fetch response body exceeds the 8 MiB limit" }
                runtime?.onFetchRecorded(plan.method, plan.recordedUrl, true, null)
                encodeCodeModeFetchResponse(response, bytes)
            }
        } finally {
            runtime?.unregisterCall(call)
        }
    }.getOrElse { error ->
        val message = error.message ?: error.javaClass.simpleName
        runtime?.onFetchRecorded(recordedMethod, recordedUrl, false, message)
        val isTimeout = isCodeModeFetchTimeout(error, runtime)
        codeModeError(
            message = if (isTimeout) "The operation timed out" else message,
            errorName = if (isTimeout) "TimeoutError" else null,
        )
    }
}

/**
 * Non-blocking fetch dispatcher used by the JS `fetch()` implementation. OkHttp runs the
 * request on its own dispatcher thread, so `Promise.all([fetch(...), fetch(...)])` is truly
 * concurrent, JS can call `AbortController.abort()` while requests are in flight, and the
 * QuickJS thread remains responsive to timers/interrupts. Completed envelopes are drained
 * by the host event loop through `__cm_fetch_results`.
 */
internal class CodeModeFetchDispatcher(
    private val runtime: CodeModeRuntimeControl,
) {
    private val nextId = AtomicInteger(1)
    private val active = ConcurrentHashMap<Int, Call>()
    private val completed = ConcurrentHashMap<Int, String>()

    fun start(rawRequest: String): String {
        return try {
            val plan = prepareCodeModeFetch(rawRequest, runtime)
            val id = nextId.getAndIncrement()
            val call = plan.client.newCall(plan.request)
            active[id] = call
            runtime.registerCall(call)
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    active.remove(id)
                    runtime.unregisterCall(call)
                    val message = e.message ?: e.javaClass.simpleName
                    if (completed.containsKey(id)) return
                    runtime.onFetchRecorded(plan.method, plan.recordedUrl, false, message)
                    val isTimeout = isCodeModeFetchTimeout(e, runtime)
                    completed[id] = codeModeError(
                        message = if (isTimeout) "The operation timed out" else message,
                        errorName = if (isTimeout) "TimeoutError" else null,
                    )
                }

                override fun onResponse(call: Call, response: okhttp3.Response) {
                    active.remove(id)
                    runtime.unregisterCall(call)
                    if (completed.containsKey(id)) {
                        response.close()
                        return
                    }
                    val envelope = try {
                        response.use { res ->
                            if (plan.redirectMode == "error" && res.code in 300..399) {
                                throw IllegalStateException("fetch redirected while redirect mode was 'error'")
                            }
                            val (bytes, truncated) = res.body.source().let { source ->
                                readCodeModeBody(source, CODE_MODE_FETCH_BODY_LIMIT)
                            }
                            check(!truncated) { "fetch response body exceeds the 8 MiB limit" }
                            runtime.onFetchRecorded(plan.method, plan.recordedUrl, true, null)
                            encodeCodeModeFetchResponse(res, bytes)
                        }
                    } catch (error: Throwable) {
                        val message = error.message ?: error.javaClass.simpleName
                        runtime.onFetchRecorded(plan.method, plan.recordedUrl, false, message)
                        codeModeError(message)
                    }
                    completed[id] = envelope
                }
            })
            buildJsonObject { put("id", id) }.toString()
        } catch (error: Throwable) {
            val message = error.message ?: error.javaClass.simpleName
            val isTimeout = error is CodeModeFetchTimeoutException
            codeModeError(
                message = if (isTimeout) "The operation timed out" else message,
                errorName = if (isTimeout) "TimeoutError" else null,
            )
        }
    }

    fun cancel(id: Int) {
        val call = active.remove(id) ?: return
        runtime.unregisterCall(call)
        runCatching { call.cancel() }
    }

    fun drainCompleted(): String {
        val ids = completed.keys.toList()
        if (ids.isEmpty()) return "[]"
        return ids.joinToString(separator = ",", prefix = "[", postfix = "]") { id ->
            val envelope = completed.remove(id) ?: "{\"__cm_error\":\"cancelled\"}"
            buildJsonObject {
                put("id", id)
                put("envelope", envelope)
            }.toString()
        }
    }
}

private val HIERARCHICAL_WEB_SCHEMES = setOf("http", "https", "ws", "wss", "ftp")

internal fun parseCodeModeUrl(url: String, base: String?): String = runCatching {
    val normalized = url.trim().replace(" ", "%20")
    val parsed = if (base.isNullOrBlank()) {
        URI(normalized)
    } else {
        URI(base.trim()).resolve(normalized)
    }
    require(parsed.isAbsolute) { "URL must be absolute or have a valid base URL" }
    val rawAuthority = parsed.rawAuthority.orEmpty()
    val userInfo = parsed.rawUserInfo.orEmpty()
    val rawHost = parsed.host ?: rawAuthority.substringAfterLast('@').let { afterAt ->
        if (afterAt.startsWith("[")) afterAt.substringBefore(']') + "]" else afterAt.substringBefore(':')
    }
    val unbracketedHost = rawHost.removePrefix("[").removeSuffix("]")
    val bracketedHost = if (unbracketedHost.contains(':')) "[$unbracketedHost]" else unbracketedHost
    val port = if (parsed.port >= 0) parsed.port.toString() else ""
    val authorityWithoutUserInfo = buildString {
        append(bracketedHost)
        if (port.isNotEmpty()) append(':').append(port)
    }
    val scheme = parsed.scheme.lowercase(Locale.US)
    val isWebScheme = scheme in HIERARCHICAL_WEB_SCHEMES
    val rawPath = parsed.rawPath.orEmpty().let { p ->
        if (isWebScheme && p.isEmpty()) "/" else p
    }
    val origin = if (unbracketedHost.isNotEmpty() && isWebScheme) {
        "$scheme://$authorityWithoutUserInfo"
    } else {
        "null"
    }
    val canonicalHref = if (isWebScheme && parsed.rawPath.isNullOrEmpty() && parsed.rawAuthority != null) {
        buildString {
            append(scheme).append("://").append(parsed.rawAuthority).append('/')
            parsed.rawQuery?.let { append('?').append(it) }
            parsed.rawFragment?.let { append('#').append(it) }
        }
    } else {
        parsed.toString()
    }
    buildJsonObject {
        put("href", canonicalHref)
        put("protocol", "$scheme:")
        put("username", userInfo.substringBefore(':'))
        put("password", if (':' in userInfo) userInfo.substringAfter(':') else "")
        put("host", authorityWithoutUserInfo)
        put("hostname", unbracketedHost)
        put("port", port)
        put("pathname", rawPath)
        put("search", parsed.rawQuery?.let { "?$it" } ?: "")
        put("hash", parsed.rawFragment?.let { "#$it" } ?: "")
        put("origin", origin)
    }.toString()
}.getOrElse { codeModeError(it.message ?: "Invalid URL") }

internal fun mutateCodeModeUrl(rawUrl: String, property: String, value: String): String = runCatching {
    val original = URI(rawUrl)
    var scheme = original.scheme.lowercase(Locale.US)
    var rawUserInfo: String? = original.rawUserInfo
    var host = original.host?.removePrefix("[")?.removeSuffix("]")
    var port = original.port
    var rawPath = original.rawPath.orEmpty()
    var rawQuery: String? = original.rawQuery
    var rawFragment: String? = original.rawFragment

    when (property) {
        "protocol" -> scheme = value.removeSuffix(":").lowercase(Locale.US)
        "username" -> {
            val encodedUser = value.replace(" ", "%20")
            rawUserInfo = if (rawUserInfo?.contains(':') == true) {
                encodedUser + ":" + rawUserInfo.substringAfter(':')
            } else {
                encodedUser.ifEmpty { null }
            }
        }
        "password" -> {
            val encodedPass = value.replace(" ", "%20")
            val user = rawUserInfo?.substringBefore(':').orEmpty()
            rawUserInfo = if (user.isEmpty() && encodedPass.isEmpty()) null else "$user:$encodedPass"
        }
        "host", "hostname" -> {
            val trimmed = value.trim()
            if (property == "host") {
                if (trimmed.startsWith("[")) {
                    val endIdx = trimmed.indexOf(']')
                    require(endIdx > 0) { "Invalid IPv6 host: $value" }
                    host = trimmed.substring(1, endIdx)
                    val rest = trimmed.substring(endIdx + 1)
                    port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: -1 else -1
                } else if (':' in trimmed) {
                    host = trimmed.substringBefore(':')
                    port = trimmed.substringAfter(':').toIntOrNull() ?: -1
                } else {
                    host = trimmed
                    port = -1
                }
            } else {
                host = trimmed.removePrefix("[").removeSuffix("]")
            }
        }
        "port" -> port = value.trim().toIntOrNull() ?: -1
        "pathname" -> {
            val encoded = value.replace(" ", "%20")
            rawPath = when {
                encoded.isEmpty() -> "/"
                encoded.startsWith("/") -> encoded
                else -> "/$encoded"
            }
        }
        "search" -> {
            val q = value.removePrefix("?").replace(" ", "%20")
            rawQuery = q.ifEmpty { null }
        }
        "hash" -> {
            val h = value.removePrefix("#").replace(" ", "%20")
            rawFragment = h.ifEmpty { null }
        }
        else -> throw IllegalArgumentException("Unsupported URL property: $property")
    }

    // Reassemble raw URI directly so pre-existing %XX sequences in untouched components are
    // NEVER double-encoded (java.net.URI's 7-arg constructor re-encodes '%' into '%25').
    val rebuilt = buildString {
        append(scheme).append(':')
        if (!host.isNullOrEmpty()) {
            append("//")
            if (!rawUserInfo.isNullOrEmpty()) {
                append(rawUserInfo).append('@')
            }
            if (host.contains(':')) append('[').append(host).append(']') else append(host)
            if (port >= 0) append(':').append(port)
        }
        append(if (rawPath.isEmpty() && scheme in HIERARCHICAL_WEB_SCHEMES) "/" else rawPath)
        rawQuery?.let { append('?').append(it) }
        rawFragment?.let { append('#').append(it) }
    }
    parseCodeModeUrl(rebuilt, null)
}.getOrElse { codeModeError(it.message ?: "Invalid URL mutation") }

private fun localeFrom(raw: String): Locale =
    Locale.forLanguageTag(raw.replace('_', '-').ifBlank { "en-US" })

private fun formatCodeModeNumber(locale: String, optionsRaw: String, value: Double): String {
    val options = standardLibraryJson.parseToJsonElement(optionsRaw).jsonObject
    val style = options["style"]?.jsonPrimitive?.contentOrNull ?: "decimal"
    val formatter = when (style) {
        "currency" -> NumberFormat.getCurrencyInstance(localeFrom(locale))
        "percent" -> NumberFormat.getPercentInstance(localeFrom(locale))
        else -> NumberFormat.getNumberInstance(localeFrom(locale))
    }
    if (style == "currency") {
        val currency = options["currency"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US)
            ?: throw IllegalArgumentException("currency is required when style is 'currency'")
        formatter.currency = Currency.getInstance(currency)
    }
    options["useGrouping"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()?.let {
        formatter.isGroupingUsed = it
    }
    options["minimumIntegerDigits"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.let {
        formatter.minimumIntegerDigits = it.coerceIn(1, 21)
    }
    options["minimumFractionDigits"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.let {
        formatter.minimumFractionDigits = it.coerceIn(0, 20)
    }
    options["maximumFractionDigits"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.let {
        formatter.maximumFractionDigits = it.coerceIn(0, 20)
    }
    return formatter.format(value)
}

private fun formatCodeModeDate(locale: String, optionsRaw: String, timestamp: Double): String {
    val options = standardLibraryJson.parseToJsonElement(optionsRaw).jsonObject
    val localeValue = localeFrom(locale)
    val dateStyle = when (options["dateStyle"]?.jsonPrimitive?.contentOrNull) {
        "full" -> DateFormat.FULL
        "long" -> DateFormat.LONG
        "short" -> DateFormat.SHORT
        else -> DateFormat.MEDIUM
    }
    val timeStyle = when (options["timeStyle"]?.jsonPrimitive?.contentOrNull) {
        "full" -> DateFormat.FULL
        "long" -> DateFormat.LONG
        "short" -> DateFormat.SHORT
        else -> DateFormat.MEDIUM
    }
    val hasDate = options["dateStyle"] != null || listOf("year", "month", "day", "weekday").any {
        options[it] != null
    }
    val hasTime = options["timeStyle"] != null || listOf("hour", "minute", "second").any {
        options[it] != null
    }
    val formatter = when {
        hasDate && hasTime -> DateFormat.getDateTimeInstance(dateStyle, timeStyle, localeValue)
        hasTime -> DateFormat.getTimeInstance(timeStyle, localeValue)
        else -> DateFormat.getDateInstance(dateStyle, localeValue)
    }
    options["timeZone"]?.jsonPrimitive?.contentOrNull?.let { formatter.timeZone = TimeZone.getTimeZone(it) }
    return formatter.format(Date(timestamp.toLong()))
}

/** Installs pure-computation and guarded-network APIs. Every host function is captured then hidden. */
internal object CodeModeStandardLibrary {
    fun install(
        context: QuickJSContext,
        runtime: CodeModeRuntimeControl = CodeModeRuntimeControl(
            deadlineMs = System.currentTimeMillis() + CODE_MODE_MAX_TIMER_DELAY_MS,
            fetchEnabled = true,
        ),
    ) {
        val global = context.globalObject
        fun bind(name: String, function: JSCallFunction) = global.setProperty(name, function)
        val fetchDispatcher = CodeModeFetchDispatcher(runtime)
        val startNanos = System.nanoTime()
        val timeOriginMs = System.currentTimeMillis().toDouble()

        bind("__cm_now") { (System.nanoTime() - startNanos) / 1_000_000.0 }
        bind("__cm_time_origin") { timeOriginMs }
        bind("__cm_fetch_enabled") { runtime.fetchEnabled }
        bind("__cm_utf8_encode") { args ->
            (args.getOrNull(0) as? String).orEmpty().toByteArray(Charsets.UTF_8)
        }
        bind("__cm_utf8_decode") { args ->
            val bytes = args.getOrNull(0) as? ByteArray ?: ByteArray(0)
            val fatal = args.getOrNull(1) as? Boolean == true
            val decoder = Charsets.UTF_8.newDecoder()
            val action = if (fatal) CodingErrorAction.REPORT else CodingErrorAction.REPLACE
            decoder.onMalformedInput(action).onUnmappableCharacter(action)
            try {
                decoder.decode(ByteBuffer.wrap(bytes)).toString()
            } catch (error: CharacterCodingException) {
                throw IllegalArgumentException("The encoded data was not valid UTF-8", error)
            }
        }
        bind("__cm_btoa") { args ->
            val value = args.getOrNull(0) as? String ?: ""
            require(value.all { it.code <= 0xff }) { "btoa input contains a character outside Latin-1" }
            Base64.getEncoder().encodeToString(ByteArray(value.length) { value[it].code.toByte() })
        }
        bind("__cm_atob") { args ->
            val value = (args.getOrNull(0) as? String ?: "").filterNot { it.isWhitespace() }
            require(value.length % 4 != 1) { "Invalid base64 input" }
            val padded = value + "=".repeat((4 - value.length % 4) % 4)
            String(Base64.getDecoder().decode(padded), Charsets.ISO_8859_1)
        }
        bind("__cm_base64_decode") { args ->
            Base64.getDecoder().decode((args.getOrNull(0) as? String).orEmpty())
        }
        bind("__cm_base64_encode") { args ->
            Base64.getEncoder().encodeToString(args.getOrNull(0) as? ByteArray ?: ByteArray(0))
        }
        bind("__cm_random_bytes") { args ->
            val size = (args.getOrNull(0) as? Number)?.toInt()?.coerceIn(0, 65_536) ?: 0
            ByteArray(size).also(secureRandom::nextBytes)
        }
        bind("__cm_random_uuid") { UUID.randomUUID().toString() }
        bind("__cm_digest") { args ->
            val algorithm = (args.getOrNull(0) as? String)?.uppercase(Locale.US)?.replace('-', '_')
                ?: throw IllegalArgumentException("Digest algorithm is required")
            val javaName = when (algorithm) {
                "SHA_1" -> "SHA-1"
                "SHA_256" -> "SHA-256"
                "SHA_384" -> "SHA-384"
                "SHA_512" -> "SHA-512"
                else -> throw IllegalArgumentException("Unsupported digest algorithm: $algorithm")
            }
            MessageDigest.getInstance(javaName).digest(args.getOrNull(1) as? ByteArray ?: ByteArray(0))
        }
        bind("__cm_url_parse") { args ->
            parseCodeModeUrl(args.getOrNull(0) as? String ?: "", args.getOrNull(1) as? String)
        }
        bind("__cm_url_mutate") { args ->
            mutateCodeModeUrl(
                rawUrl = args.getOrNull(0) as? String ?: "",
                property = args.getOrNull(1) as? String ?: "",
                value = args.getOrNull(2) as? String ?: "",
            )
        }
        bind("__cm_fetch_start") { args ->
            fetchDispatcher.start(args.getOrNull(0) as? String ?: "{}")
        }
        bind("__cm_fetch_cancel") { args ->
            (args.getOrNull(0) as? Number)?.toInt()?.let(fetchDispatcher::cancel)
        }
        bind("__cm_fetch_results") { fetchDispatcher.drainCompleted() }
        bind("__cm_number_format") { args ->
            formatCodeModeNumber(
                locale = args.getOrNull(0) as? String ?: "en-US",
                optionsRaw = args.getOrNull(1) as? String ?: "{}",
                value = (args.getOrNull(2) as? Number)?.toDouble()
                    ?: standardLibraryJson.parseToJsonElement(args.getOrNull(2) as? String ?: "0")
                        .jsonPrimitive.doubleOrNull ?: 0.0,
            )
        }
        bind("__cm_date_format") { args ->
            formatCodeModeDate(
                locale = args.getOrNull(0) as? String ?: "en-US",
                optionsRaw = args.getOrNull(1) as? String ?: "{}",
                timestamp = (args.getOrNull(2) as? Number)?.toDouble() ?: 0.0,
            )
        }
        bind("__cm_collator_compare") { args ->
            val collator = Collator.getInstance(localeFrom(args.getOrNull(0) as? String ?: "en-US"))
            collator.compare(args.getOrNull(1) as? String ?: "", args.getOrNull(2) as? String ?: "")
        }

        context.evaluate(CODE_MODE_STANDARD_LIBRARY_JS)
    }
}

// Self-contained JS runtime stdlib: no package loader, Node builtins, DOM, filesystem, shell,
// or Java reflection bridge. Native functions are captured privately and deleted from globalThis.
internal val CODE_MODE_STANDARD_LIBRARY_JS = """
(function() {
    "use strict";
    const nowNative = globalThis.__cm_now;
    const timeOriginNative = globalThis.__cm_time_origin;
    const fetchEnabledNative = globalThis.__cm_fetch_enabled;
    const utf8EncodeNative = globalThis.__cm_utf8_encode;
    const utf8DecodeNative = globalThis.__cm_utf8_decode;
    const btoaNative = globalThis.__cm_btoa;
    const atobNative = globalThis.__cm_atob;
    const base64DecodeNative = globalThis.__cm_base64_decode;
    const base64EncodeNative = globalThis.__cm_base64_encode;
    const randomBytesNative = globalThis.__cm_random_bytes;
    const randomUuidNative = globalThis.__cm_random_uuid;
    const digestNative = globalThis.__cm_digest;
    const urlParseNative = globalThis.__cm_url_parse;
    const urlMutateNative = globalThis.__cm_url_mutate;
    const fetchStartNative = globalThis.__cm_fetch_start;
    const fetchCancelNative = globalThis.__cm_fetch_cancel;
    const fetchResultsNative = globalThis.__cm_fetch_results;
    const numberFormatNative = globalThis.__cm_number_format;
    const dateFormatNative = globalThis.__cm_date_format;
    const collatorCompareNative = globalThis.__cm_collator_compare;

    function expose(name, value) {
        Object.defineProperty(globalThis, name, { value: value, writable: true, configurable: true });
    }
    function isArrayBuffer(input) {
        return input instanceof ArrayBuffer || Object.prototype.toString.call(input) === "[object ArrayBuffer]";
    }
    function copyBytes(input) {
        if (input == null) return new Uint8Array(0);
        if (isArrayBuffer(input)) return new Uint8Array(input.slice(0));
        if (ArrayBuffer.isView(input)) {
            return new Uint8Array(input.buffer.slice(input.byteOffset, input.byteOffset + input.byteLength));
        }
        throw new TypeError("Expected an ArrayBuffer or ArrayBufferView");
    }
    function bytesToBuffer(bytes) {
        return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
    }
    function abortError() {
        return new DOMException("The operation was aborted", "AbortError");
    }

    class DOMException extends Error {
        constructor(message, name) {
            super(String(message == null ? "" : message));
            this.name = String(name == null ? "Error" : name);
        }
    }
    expose("DOMException", DOMException);

    class TextEncoder {
        get encoding() { return "utf-8"; }
        encode(input) { return new Uint8Array(utf8EncodeNative(String(input == null ? "" : input))); }
        encodeInto(source, destination) {
            if (!(destination instanceof Uint8Array)) throw new TypeError("destination must be a Uint8Array");
            let read = 0;
            let written = 0;
            for (const character of String(source)) {
                const encoded = this.encode(character);
                if (written + encoded.length > destination.length) break;
                destination.set(encoded, written);
                written += encoded.length;
                read += character.length;
            }
            return { read: read, written: written };
        }
    }
    class TextDecoder {
        constructor(encoding, options) {
            const normalized = String(encoding == null ? "utf-8" : encoding).toLowerCase().replace("_", "-");
            if (["utf-8", "utf8", "unicode-1-1-utf-8"].indexOf(normalized) < 0) {
                throw new RangeError("Only UTF-8 is supported by CodeMode TextDecoder");
            }
            this.encoding = "utf-8";
            this.fatal = Boolean(options && options.fatal);
            this.ignoreBOM = Boolean(options && options.ignoreBOM);
        }
        decode(input, options) {
            if (options && options.stream) throw new RangeError("Streaming decode is not supported");
            const bytes = copyBytes(input);
            let result = utf8DecodeNative(bytesToBuffer(bytes), this.fatal);
            if (!this.ignoreBOM && result.charCodeAt(0) === 0xfeff) result = result.slice(1);
            return result;
        }
    }
    expose("TextEncoder", TextEncoder);
    expose("TextDecoder", TextDecoder);
    expose("btoa", function(value) { return btoaNative(String(value)); });
    expose("atob", function(value) { return atobNative(String(value)); });

    function structuredClone(value, options) {
        const transfer = options && options.transfer;
        if (transfer && transfer.length) throw new DOMException("Transfer is not supported", "NotSupportedError");
        const seen = new Map();
        function clone(item) {
            if (item == null || typeof item === "string" || typeof item === "number" ||
                typeof item === "boolean" || typeof item === "bigint" || typeof item === "undefined") return item;
            if (typeof item === "function" || typeof item === "symbol") {
                throw new DOMException("Value is not cloneable", "DataCloneError");
            }
            if (seen.has(item)) return seen.get(item);
            if (item instanceof Date) return new Date(item.getTime());
            if (item instanceof RegExp) {
                const result = new RegExp(item.source, item.flags);
                result.lastIndex = item.lastIndex;
                return result;
            }
            if (isArrayBuffer(item)) return item.slice(0);
            if (ArrayBuffer.isView(item)) {
                const buffer = clone(item.buffer);
                if (item instanceof DataView) return new DataView(buffer, item.byteOffset, item.byteLength);
                return new item.constructor(buffer, item.byteOffset, item.length);
            }
            if (item instanceof Map) {
                const result = new Map();
                seen.set(item, result);
                item.forEach(function(v, k) { result.set(clone(k), clone(v)); });
                return result;
            }
            if (item instanceof Set) {
                const result = new Set();
                seen.set(item, result);
                item.forEach(function(v) { result.add(clone(v)); });
                return result;
            }
            if (item instanceof Error) {
                const result = new Error(item.message);
                result.name = item.name;
                seen.set(item, result);
                return result;
            }
            const result = Array.isArray(item) ? [] : {};
            seen.set(item, result);
            Object.keys(item).forEach(function(key) { result[key] = clone(item[key]); });
            return result;
        }
        return clone(value);
    }
    expose("structuredClone", structuredClone);

    function formEncode(value) {
        const bytes = new TextEncoder().encode(value);
        let output = "";
        for (let i = 0; i < bytes.length; i++) {
            const b = bytes[i];
            if ((b >= 0x41 && b <= 0x5a) || (b >= 0x61 && b <= 0x7a) ||
                (b >= 0x30 && b <= 0x39) || b === 0x2a || b === 0x2d || b === 0x2e || b === 0x5f) {
                output += String.fromCharCode(b);
            } else if (b === 0x20) output += "+";
            else output += "%" + b.toString(16).toUpperCase().padStart(2, "0");
        }
        return output;
    }
    function formDecode(value) {
        const source = value.replace(/\+/g, " ");
        const bytes = [];
        for (let i = 0; i < source.length;) {
            if (source[i] === "%" && /^[0-9a-fA-F]{2}$/.test(source.slice(i + 1, i + 3))) {
                bytes.push(parseInt(source.slice(i + 1, i + 3), 16));
                i += 3;
            } else {
                const character = String.fromCodePoint(source.codePointAt(i));
                const encoded = new TextEncoder().encode(character);
                for (let j = 0; j < encoded.length; j++) bytes.push(encoded[j]);
                i += character.length;
            }
        }
        return new TextDecoder().decode(new Uint8Array(bytes));
    }
    function parseQueryEntries(init) {
        const out = [];
        if (init == null || init === "") return out;
        if (typeof init === "string") {
            const query = init.charAt(0) === "?" ? init.slice(1) : init;
            if (!query) return out;
            query.split("&").forEach((pair) => {
                if (!pair) return;
                const index = pair.indexOf("=");
                out.push([
                    formDecode(index < 0 ? pair : pair.slice(0, index)),
                    formDecode(index < 0 ? "" : pair.slice(index + 1)),
                ]);
            });
        } else if (init instanceof URLSearchParams) {
            init.forEach((value, key) => out.push([String(key), String(value)]));
        } else if (Array.isArray(init)) {
            init.forEach((pair) => {
                if (!Array.isArray(pair) || pair.length !== 2) throw new TypeError("Expected name/value pairs");
                out.push([String(pair[0]), String(pair[1])]);
            });
        } else if (typeof init[Symbol.iterator] === "function") {
            for (const pair of init) out.push([String(pair[0]), String(pair[1])]);
        } else {
            Object.keys(Object(init)).forEach((key) => out.push([String(key), String(init[key])]));
        }
        return out;
    }
    class URLSearchParams {
        constructor(init, onChange) {
            this._entries = parseQueryEntries(init);
            // Attach _onChange AFTER initial parsing to avoid N redundant URL mutations in constructor.
            this._onChange = typeof onChange === "function" ? onChange : null;
        }
        _replaceFromQuery(query) {
            this._entries = parseQueryEntries(query);
        }
        _changed() { if (this._onChange) this._onChange(this.toString()); }
        get size() { return this._entries.length; }
        append(name, value) { this._entries.push([String(name), String(value)]); this._changed(); }
        delete(name, value) {
            name = String(name);
            this._entries = this._entries.filter((entry) => entry[0] !== name ||
                (arguments.length > 1 && entry[1] !== String(value)));
            this._changed();
        }
        get(name) { const entry = this._entries.find((entry) => entry[0] === String(name)); return entry ? entry[1] : null; }
        getAll(name) { return this._entries.filter((entry) => entry[0] === String(name)).map((entry) => entry[1]); }
        has(name, value) {
            return this._entries.some((entry) => entry[0] === String(name) &&
                (arguments.length < 2 || entry[1] === String(value)));
        }
        set(name, value) {
            name = String(name); value = String(value);
            let found = false;
            this._entries = this._entries.filter(function(entry) {
                if (entry[0] !== name) return true;
                if (found) return false;
                found = true; entry[1] = value; return true;
            });
            if (!found) this._entries.push([name, value]);
            this._changed();
        }
        sort() {
            let index = 0;
            this._entries = this._entries.map((entry) => [entry, index++]).sort(function(a, b) {
                return a[0][0] < b[0][0] ? -1 : a[0][0] > b[0][0] ? 1 : a[1] - b[1];
            }).map((entry) => entry[0]);
            this._changed();
        }
        forEach(callback, thisArg) { this._entries.forEach((entry) => callback.call(thisArg, entry[1], entry[0], this)); }
        *keys() { for (const entry of this._entries) yield entry[0]; }
        *values() { for (const entry of this._entries) yield entry[1]; }
        *entries() { for (const entry of this._entries) yield [entry[0], entry[1]]; }
        [Symbol.iterator]() { return this.entries(); }
        toString() { return this._entries.map((entry) => formEncode(entry[0]) + "=" + formEncode(entry[1])).join("&"); }
    }
    expose("URLSearchParams", URLSearchParams);

    function parseUrl(url, base) {
        const envelope = JSON.parse(urlParseNative(String(url), base == null ? null : String(base)));
        if (envelope.__cm_error) throw new TypeError(envelope.__cm_error);
        return envelope;
    }
    function mutateUrl(url, property, value) {
        const envelope = JSON.parse(urlMutateNative(url.href, property, String(value)));
        if (envelope.__cm_error) throw new TypeError(envelope.__cm_error);
        return envelope;
    }
    class URL {
        constructor(url, base) {
            this._url = parseUrl(url, base);
            this._searchParams = new URLSearchParams(this._url.search.replace(/^\?/, ""), (query) => {
                this._setSearch(query ? "?" + query : "", false);
            });
        }
        get href() { return this._url.href; }
        set href(value) { this._url = parseUrl(value, null); this._syncParams(); }
        get protocol() { return this._url.protocol; }
        set protocol(value) { this._mutate("protocol", value); }
        get username() { return this._url.username; }
        set username(value) { this._mutate("username", value); }
        get password() { return this._url.password; }
        set password(value) { this._mutate("password", value); }
        get host() { return this._url.host; }
        set host(value) { this._mutate("host", value); }
        get hostname() { return this._url.hostname; }
        set hostname(value) { this._mutate("hostname", value); }
        get port() { return this._url.port; }
        set port(value) { this._mutate("port", value); }
        get pathname() { return this._url.pathname; }
        set pathname(value) { this._mutate("pathname", value); }
        get search() { return this._url.search; }
        set search(value) { this._setSearch(value ? (String(value)[0] === "?" ? String(value) : "?" + value) : "", true); }
        get hash() { return this._url.hash; }
        set hash(value) { this._mutate("hash", value); }
        get origin() { return this._url.origin; }
        get searchParams() { return this._searchParams; }
        _mutate(property, value) {
            this._url = mutateUrl(this, property, value);
            this._syncParams();
        }
        _setSearch(search, syncBack) {
            const base = this.href.split("#")[0].split("?")[0];
            this._url = parseUrl(base + search + this.hash, null);
            if (syncBack) this._syncParams();
        }
        _syncParams() {
            if (!this._searchParams) return;
            const query = this._url.search.replace(/^\?/, "");
            // Mutate in place so existing `const sp = url.searchParams` references stay live.
            this._searchParams._replaceFromQuery(query);
        }
        toString() { return this.href; }
        toJSON() { return this.href; }
        static canParse(url, base) { try { parseUrl(url, base); return true; } catch (_) { return false; } }
        static parse(url, base) { try { return new URL(url, base); } catch (_) { return null; } }
    }
    expose("URL", URL);

    class Event {
        constructor(type, options) {
            this.type = String(type);
            this.bubbles = Boolean(options && options.bubbles);
            this.cancelable = Boolean(options && options.cancelable);
            this.defaultPrevented = false;
        }
        preventDefault() { if (this.cancelable) this.defaultPrevented = true; }
    }
    class EventTarget {
        constructor() { this._listeners = {}; }
        addEventListener(type, callback) {
            if (typeof callback !== "function") return;
            (this._listeners[type] || (this._listeners[type] = [])).push(callback);
        }
        removeEventListener(type, callback) {
            this._listeners[type] = (this._listeners[type] || []).filter((item) => item !== callback);
        }
        dispatchEvent(event) {
            (this._listeners[event.type] || []).slice().forEach((callback) => callback.call(this, event));
            return !event.defaultPrevented;
        }
    }
    expose("Event", Event);
    expose("EventTarget", EventTarget);

    // Real deadline-sorted macrotask timer queue driven by the host event loop.
    // Prevents blocking microtasks, enforces chronological ordering, supports concurrent
    // Promise.all([sleep(...), sleep(...)]), bounds total timers, and drops unref timers once settled.
    let nextTimerId = 1;
    const MAX_TIMERS = $CODE_MODE_MAX_TIMERS;
    const timers = new Map();

    function clampDelay(delay) {
        const n = Number(delay);
        if (!Number.isFinite(n) || n < 0) return 0;
        return Math.min($CODE_MODE_MAX_TIMER_DELAY_MS, n);
    }
    function scheduleTimer(callback, delay, args, interval, unref) {
        if (typeof callback !== "function") throw new TypeError("Timer callback must be a function");
        if (timers.size >= MAX_TIMERS) {
            throw new RangeError("code_mode exceeded maximum of " + MAX_TIMERS + " active timers");
        }
        const id = nextTimerId++;
        const ms = clampDelay(delay);
        timers.set(id, {
            id: id,
            callback: callback,
            args: args,
            delay: ms,
            dueAt: nowNative() + ms,
            interval: Boolean(interval),
            unref: Boolean(unref),
        });
        return id;
    }
    function setTimeout(callback, delay) {
        const args = Array.prototype.slice.call(arguments, 2);
        return scheduleTimer(callback, delay, args, false, false);
    }
    function clearTimeout(id) { timers.delete(id); }
    function setInterval(callback, delay) {
        const args = Array.prototype.slice.call(arguments, 2);
        return scheduleTimer(callback, Math.max(1, clampDelay(delay)), args, true, false);
    }
    function clearInterval(id) { timers.delete(id); }
    function queueMicrotask(callback) {
        if (typeof callback !== "function") throw new TypeError("queueMicrotask callback must be a function");
        Promise.resolve().then(callback);
    }
    function sleep(milliseconds) { return new Promise((resolve) => setTimeout(resolve, milliseconds)); }
    expose("setTimeout", setTimeout);
    expose("clearTimeout", clearTimeout);
    expose("setInterval", setInterval);
    expose("clearInterval", clearInterval);
    expose("queueMicrotask", queueMicrotask);
    expose("sleep", sleep);
    expose("delay", sleep);

    Object.defineProperty(globalThis, "__cm_next_timer_wait_ms", {
        enumerable: false,
        configurable: true,
        value: function() {
            let earliest = null;
            timers.forEach(function(entry) {
                if (earliest === null || entry.dueAt < earliest.dueAt ||
                    (entry.dueAt === earliest.dueAt && entry.id < earliest.id)) {
                    earliest = entry;
                }
            });
            if (earliest === null) return -1;
            const diff = earliest.dueAt - nowNative();
            return diff > 0 ? Math.ceil(diff) : 0;
        }
    });
    Object.defineProperty(globalThis, "__cm_fire_due_timers", {
        enumerable: false,
        configurable: true,
        value: function() {
            const now = nowNative();
            const due = [];
            timers.forEach(function(entry) {
                if (entry.dueAt <= now) due.push(entry);
            });
            due.sort(function(a, b) {
                return a.dueAt !== b.dueAt ? a.dueAt - b.dueAt : a.id - b.id;
            });
            for (let i = 0; i < due.length; i++) {
                const entry = due[i];
                if (!timers.has(entry.id)) continue;
                if (entry.interval) {
                    entry.dueAt = nowNative() + entry.delay;
                } else {
                    timers.delete(entry.id);
                }
                entry.callback.apply(undefined, entry.args);
            }
            return due.length;
        }
    });

    const signalToken = {};
    class AbortSignal extends EventTarget {
        constructor(token) {
            super();
            if (token !== signalToken) throw new TypeError("Illegal constructor");
            this.aborted = false;
            this.reason = undefined;
            this.onabort = null;
            this._deadlineAt = null;
        }
        static _create() { return new AbortSignal(signalToken); }
        static abort(reason) { const signal = AbortSignal._create(); signal._abort(reason); return signal; }
        static timeout(milliseconds) {
            const signal = AbortSignal._create();
            const ms = clampDelay(milliseconds);
            signal._deadlineAt = nowNative() + ms;
            scheduleTimer(
                () => signal._abort(new DOMException("The operation timed out", "TimeoutError")),
                ms,
                [],
                false,
                true,
            );
            return signal;
        }
        _abort(reason) {
            if (this.aborted) return;
            this.aborted = true;
            this.reason = reason === undefined ? abortError() : reason;
            const event = new Event("abort");
            if (typeof this.onabort === "function") this.onabort.call(this, event);
            this.dispatchEvent(event);
        }
        throwIfAborted() { if (this.aborted) throw this.reason; }
    }
    class AbortController {
        constructor() { this.signal = AbortSignal._create(); }
        abort(reason) { this.signal._abort(reason); }
    }
    expose("AbortSignal", AbortSignal);
    expose("AbortController", AbortController);

    const performance = {
        timeOrigin: timeOriginNative(),
        now: function() { return nowNative(); },
        toJSON: function() { return { timeOrigin: this.timeOrigin }; }
    };
    expose("performance", performance);

    class Crypto {
        getRandomValues(array) {
            const allowed = [Int8Array, Uint8Array, Uint8ClampedArray, Int16Array, Uint16Array,
                Int32Array, Uint32Array, BigInt64Array, BigUint64Array];
            if (!ArrayBuffer.isView(array) || allowed.indexOf(array.constructor) < 0) {
                throw new TypeError("Expected an integer TypedArray");
            }
            if (array.byteLength > 65536) throw new DOMException("Byte length exceeds 65536", "QuotaExceededError");
            const bytes = new Uint8Array(randomBytesNative(array.byteLength));
            new Uint8Array(array.buffer, array.byteOffset, array.byteLength).set(bytes);
            return array;
        }
        randomUUID() { return randomUuidNative(); }
    }
    const crypto = new Crypto();
    crypto.subtle = Object.freeze({
        digest: function(algorithm, data) {
            return Promise.resolve().then(() => {
                const name = typeof algorithm === "string" ? algorithm : algorithm && algorithm.name;
                return digestNative(String(name || ""), bytesToBuffer(copyBytes(data)));
            });
        }
    });
    expose("crypto", crypto);

    class Headers {
        constructor(init) {
            this._map = new Map();
            if (init instanceof Headers) {
                init._map.forEach((values, name) => this._map.set(name, values.slice()));
            }
            else if (Array.isArray(init)) init.forEach((pair) => {
                if (!Array.isArray(pair) || pair.length !== 2) throw new TypeError("Headers init entries must be [name, value] pairs");
                this.append(pair[0], pair[1]);
            });
            else if (init) Object.keys(init).forEach((name) => {
                const value = init[name];
                if (Array.isArray(value)) value.forEach((item) => this.append(name, item));
                else this.set(name, value);
            });
        }
        _name(name) { return String(name).toLowerCase(); }
        append(name, value) {
            name = this._name(name);
            const existing = this._map.get(name);
            if (existing) existing.push(String(value));
            else this._map.set(name, [String(value)]);
        }
        delete(name) { this._map.delete(this._name(name)); }
        get(name) {
            const values = this._map.get(this._name(name));
            return values === undefined ? null : values.join(", ");
        }
        getSetCookie() {
            const values = this._map.get("set-cookie");
            return values === undefined ? [] : values.slice();
        }
        has(name) { return this._map.has(this._name(name)); }
        set(name, value) { this._map.set(this._name(name), [String(value)]); }
        forEach(callback, thisArg) {
            this._map.forEach((values, name) => callback.call(thisArg, values.join(", "), name, this));
        }
        *keys() { yield* this._map.keys(); }
        *values() { for (const values of this._map.values()) yield values.join(", "); }
        *entries() { for (const [name, values] of this._map) yield [name, values.join(", ")]; }
        [Symbol.iterator]() { return this.entries(); }
    }
    class Request {
        constructor(input, init) {
            init = init || {};
            const previous = input instanceof Request ? input : null;
            this.url = previous ? previous.url : String(input instanceof URL ? input.href : input);
            this.method = String(init.method || (previous && previous.method) || "GET").toUpperCase();
            this.headers = new Headers(init.headers || (previous && previous.headers) || undefined);
            this.signal = init.signal || (previous && previous.signal) || AbortSignal._create();
            const redirect = init.redirect || (previous && previous.redirect) || "follow";
            if (["follow", "error", "manual"].indexOf(redirect) < 0) {
                throw new TypeError("Invalid redirect mode: " + redirect);
            }
            this.redirect = redirect;
            this._body = init.body !== undefined ? init.body : previous && previous._body;
            this.bodyUsed = false;
        }
        _consumeBody() {
            if (this.bodyUsed) throw new TypeError("Body has already been consumed");
            this.bodyUsed = true;
            if (this._body == null) return null;
            if (typeof this._body === "string") return { body: this._body };
            if (this._body instanceof URLSearchParams) {
                if (!this.headers.has("content-type")) this.headers.set("content-type", "application/x-www-form-urlencoded;charset=UTF-8");
                return { body: this._body.toString() };
            }
            return { bodyBase64: base64EncodeNative(bytesToBuffer(copyBytes(this._body))) };
        }
    }
    class Response {
        constructor(body, init) {
            init = init || {};
            this.headers = new Headers(init.headers);
            if (body == null) {
                this._bytes = new Uint8Array(0);
            } else if (typeof body === "string") {
                if (!this.headers.has("content-type")) this.headers.set("content-type", "text/plain;charset=UTF-8");
                this._bytes = new TextEncoder().encode(body);
            } else if (body instanceof URLSearchParams) {
                if (!this.headers.has("content-type")) this.headers.set("content-type", "application/x-www-form-urlencoded;charset=UTF-8");
                this._bytes = new TextEncoder().encode(body.toString());
            } else {
                this._bytes = copyBytes(body);
            }
            this.status = init.status === undefined ? 200 : Number(init.status);
            this.statusText = init.statusText || "";
            this.url = init.url || "";
            this.redirected = Boolean(init.redirected);
            this.type = "basic";
            this.bodyUsed = false;
        }
        get ok() { return this.status >= 200 && this.status <= 299; }
        get body() { return null; }
        _take() {
            if (this.bodyUsed) throw new TypeError("Body has already been consumed");
            this.bodyUsed = true;
            return this._bytes;
        }
        arrayBuffer() { return Promise.resolve().then(() => bytesToBuffer(this._take())); }
        bytes() { return Promise.resolve().then(() => this._take()); }
        text() { return Promise.resolve().then(() => new TextDecoder().decode(this._take())); }
        json() { return this.text().then(JSON.parse); }
        clone() {
            if (this.bodyUsed) throw new TypeError("Body has already been consumed");
            return new Response(this._bytes, this);
        }
        static error() { const response = new Response(null, { status: 0 }); response.type = "error"; return response; }
        static json(data, init) {
            init = Object.assign({}, init);
            const headers = new Headers(init.headers);
            if (!headers.has("content-type")) headers.set("content-type", "application/json");
            init.headers = headers;
            return new Response(new TextEncoder().encode(JSON.stringify(data)), init);
        }
    }
    const pendingFetches = new Map();
    function fetch(input, init) {
        return new Promise((resolve, reject) => {
            try {
                const request = input instanceof Request && init === undefined ? input : new Request(input, init);
                request.signal.throwIfAborted();
                const payload = {
                    url: request.url,
                    method: request.method,
                    headers: Object.fromEntries(request.headers.entries()),
                    redirect: request.redirect,
                };
                const body = request._consumeBody();
                if (body && body.body !== undefined) payload.body = body.body;
                if (body && body.bodyBase64 !== undefined) payload.bodyBase64 = body.bodyBase64;
                if (request.signal && typeof request.signal._deadlineAt === "number") {
                    payload.timeoutMs = Math.max(0, Math.ceil(request.signal._deadlineAt - nowNative()));
                }
                const started = JSON.parse(fetchStartNative(JSON.stringify(payload)));
                if (started.__cm_error) {
                    if (started.__cm_error_name === "TimeoutError") {
                        throw new DOMException(started.__cm_error, "TimeoutError");
                    }
                    throw new TypeError(started.__cm_error);
                }
                const id = started.id;
                const entry = { settled: false };
                pendingFetches.set(id, entry);
                const cleanup = function() {
                    pendingFetches.delete(id);
                    if (request.signal) request.signal.removeEventListener("abort", onAbort);
                };
                const onAbort = function() {
                    if (entry.settled) return;
                    entry.settled = true;
                    cleanup();
                    fetchCancelNative(id);
                    const reason = request.signal && request.signal.reason !== undefined
                        ? request.signal.reason
                        : abortError();
                    reject(reason);
                };
                entry.resolve = function(response) {
                    if (entry.settled) return;
                    entry.settled = true;
                    cleanup();
                    resolve(response);
                };
                entry.reject = function(error) {
                    if (entry.settled) return;
                    entry.settled = true;
                    cleanup();
                    reject(error);
                };
                if (request.signal) {
                    if (request.signal.aborted) {
                        onAbort();
                        return;
                    }
                    request.signal.addEventListener("abort", onAbort);
                }
            } catch (error) { reject(error); }
        });
    }
    globalThis.__cm_fetch_dispatch = function() {
        const items = JSON.parse(fetchResultsNative());
        for (let i = 0; i < items.length; i++) {
            const item = items[i];
            const entry = pendingFetches.get(item.id);
            if (!entry) continue;
            const envelope = JSON.parse(item.envelope);
            if (envelope.__cm_error) {
                if (envelope.__cm_error_name === "TimeoutError") {
                    entry.reject(new DOMException(envelope.__cm_error, "TimeoutError"));
                } else {
                    entry.reject(new TypeError(envelope.__cm_error));
                }
            } else {
                entry.resolve(new Response(base64DecodeNative(envelope.bodyBase64 || ""), envelope));
            }
        }
    };
    globalThis.__cm_pending_fetches = function() { return pendingFetches.size; };
    expose("Headers", Headers);
    expose("Request", Request);
    expose("Response", Response);
    if (fetchEnabledNative()) {
        expose("fetch", fetch);
    }

    function firstLocale(locales) {
        if (Array.isArray(locales)) return String(locales[0] || "en-US");
        return String(locales || "en-US");
    }
    class NumberFormat {
        constructor(locales, options) { this._locale = firstLocale(locales); this._options = Object.assign({}, options); }
        format(value) { return numberFormatNative(this._locale, JSON.stringify(this._options), Number(value)); }
        resolvedOptions() { return Object.assign({ locale: this._locale, style: "decimal", useGrouping: true }, this._options); }
        static supportedLocalesOf(locales) { return Array.isArray(locales) ? locales.slice() : [locales]; }
    }
    class DateTimeFormat {
        constructor(locales, options) { this._locale = firstLocale(locales); this._options = Object.assign({}, options); }
        format(value) {
            const date = value === undefined ? new Date() : value instanceof Date ? value : new Date(value);
            return dateFormatNative(this._locale, JSON.stringify(this._options), date.getTime());
        }
        resolvedOptions() { return Object.assign({ locale: this._locale, calendar: "gregory", numberingSystem: "latn" }, this._options); }
        static supportedLocalesOf(locales) { return Array.isArray(locales) ? locales.slice() : [locales]; }
    }
    class Collator {
        constructor(locales, options) { this._locale = firstLocale(locales); this._options = Object.assign({}, options); }
        compare(a, b) { return collatorCompareNative(this._locale, String(a), String(b)); }
        resolvedOptions() { return Object.assign({ locale: this._locale, usage: "sort" }, this._options); }
        static supportedLocalesOf(locales) { return Array.isArray(locales) ? locales.slice() : [locales]; }
    }
    class ListFormat {
        constructor(locales, options) { this._locale = firstLocale(locales); this._options = Object.assign({}, options); }
        format(values) {
            const list = Array.from(values || [], String);
            if (list.length < 2) return list.join("");
            const type = this._options.type || "conjunction";
            const style = this._options.style || "long";
            if (style === "narrow" && type === "conjunction") return list.join(", ");
            const word = type === "disjunction" ? "or" : "and";
            if (list.length === 2) return list[0] + " " + word + " " + list[1];
            return list.slice(0, -1).join(", ") + ", " + word + " " + list[list.length - 1];
        }
        formatToParts(values) { return [{ type: "literal", value: this.format(values) }]; }
    }
    const Intl = {
        NumberFormat: NumberFormat,
        DateTimeFormat: DateTimeFormat,
        Collator: Collator,
        ListFormat: ListFormat,
        getCanonicalLocales: function(locales) { return Array.isArray(locales) ? locales.map(String) : [String(locales)]; }
    };
    expose("Intl", Intl);

    [
        "__cm_now", "__cm_time_origin", "__cm_fetch_enabled", "__cm_utf8_encode", "__cm_utf8_decode",
        "__cm_btoa", "__cm_atob", "__cm_base64_decode", "__cm_base64_encode", "__cm_random_bytes",
        "__cm_random_uuid", "__cm_digest", "__cm_url_parse", "__cm_url_mutate",
        "__cm_fetch_start", "__cm_fetch_cancel", "__cm_fetch_results", "__cm_number_format",
        "__cm_date_format", "__cm_collator_compare"
    ].forEach(function(name) { delete globalThis[name]; });
})();
"""
