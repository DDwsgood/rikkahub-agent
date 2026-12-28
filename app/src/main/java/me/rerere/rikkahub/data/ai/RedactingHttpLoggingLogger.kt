package me.rerere.rikkahub.data.ai

import android.util.Log
import okhttp3.logging.HttpLoggingInterceptor

/**
 * HttpLoggingInterceptor.Logger that redacts secrets before handing a line to the log sink.
 * The default sink logs to logcat under the standard "OkHttp" tag; JVM tests inject a sink
 * to inspect the sanitized output without Android framework calls.
 */
internal class RedactingHttpLoggingLogger(
    private val sink: (String) -> Unit = { message -> Log.d(TAG, message) },
) : HttpLoggingInterceptor.Logger {
    override fun log(message: String) {
        sink(DebugHttpLogRedactor.sanitizeLine(message))
    }

    companion object {
        const val TAG = "OkHttp"
    }
}
