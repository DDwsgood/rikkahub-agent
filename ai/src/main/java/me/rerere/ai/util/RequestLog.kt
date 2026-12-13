package me.rerere.ai.util

import android.util.Log
import me.rerere.common.android.Logging

/**
 * 打印会带出对话内容的调试日志（流式事件、完整响应体等），只在调试构建里执行。
 *
 * 这些内容包含模型回复、推理过程和工具调用参数，发布版写进 logcat 既泄露隐私，
 * 又会按帧刷屏把环形缓冲区里别的日志挤掉 (#2415)。
 */
internal inline fun logResponseContent(tag: String, message: () -> String) {
    if (Logging.isDebugLoggingEnabled()) Log.d(tag, message())
}
