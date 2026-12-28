package me.rerere.ai.util

import android.util.Log
import me.rerere.common.android.Logging

internal const val MAX_LOG_CONTENT_CHARS = 4_000

/**
 * 调试日志里的请求/响应体可能非常大（例如历史消息中的图片 base64），限长避免刷屏。
 */
@PublishedApi
internal fun truncateLogContent(content: String, maxChars: Int = MAX_LOG_CONTENT_CHARS): String {
    if (content.length <= maxChars) return content
    return content.take(maxChars) + "... [${content.length - maxChars} chars truncated]"
}

/**
 * 打印请求体，只在调试构建里执行；调用方负责先脱敏敏感字段。
 */
internal inline fun logRequestBody(tag: String, name: String, body: () -> String) {
    if (Logging.isDebugLoggingEnabled()) Log.i(tag, "$name: ${truncateLogContent(body())}")
}

/**
 * 流解析异常的消息可能内嵌原始响应片段（例如 kotlinx.serialization 的 JSON input 提示）。
 * 发布版只记录异常类型，调试构建才附带消息和堆栈。
 */
internal fun streamParseFailureLogMessage(error: Throwable, debug: Boolean): String =
    if (debug) {
        "onEvent: skipping malformed chunk (${error.message})"
    } else {
        "onEvent: skipping malformed chunk (${error.javaClass.simpleName})"
    }

internal fun logStreamParseFailure(tag: String, error: Throwable) {
    val debug = Logging.isDebugLoggingEnabled()
    val message = streamParseFailureLogMessage(error, debug)
    if (debug) {
        Log.w(tag, message, error)
    } else {
        Log.w(tag, message)
    }
}

/**
 * 打印会带出对话内容的调试日志（流式事件、完整响应体等），只在调试构建里执行。
 *
 * 这些内容包含模型回复、推理过程和工具调用参数，发布版写进 logcat 既泄露隐私，
 * 又会按帧刷屏把环形缓冲区里别的日志挤掉 (#2415)。
 */
internal inline fun logResponseContent(tag: String, message: () -> String) {
    if (Logging.isDebugLoggingEnabled()) Log.d(tag, truncateLogContent(message()))
}
