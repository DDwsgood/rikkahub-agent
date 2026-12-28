package me.rerere.ai.provider.providers

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

internal fun okHttpClientReturning(
    code: Int,
    body: String = "",
    contentType: String = "application/json",
    headers: Map<String, String> = emptyMap(),
    onRequest: ((Request) -> Unit)? = null,
): OkHttpClient = OkHttpClient.Builder()
    .addInterceptor { chain ->
        onRequest?.invoke(chain.request())
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "HTTP $code")
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .body(
                body.toResponseBody(
                    contentType.takeIf { it.isNotBlank() }?.toMediaType()
                )
            )
            .build()
    }
    .build()

internal fun okHttpClientThrowing(error: Throwable): OkHttpClient = OkHttpClient.Builder()
    .addInterceptor { throw error }
    .build()
