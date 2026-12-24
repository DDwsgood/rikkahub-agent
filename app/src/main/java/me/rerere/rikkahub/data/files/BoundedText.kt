package me.rerere.rikkahub.data.files

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer

/** Read one extra byte to distinguish an exact fit from a truncated stream. */
internal fun readBoundedBytes(stream: InputStream, maxBytes: Int): Pair<ByteArray, Boolean> {
    val buffer = ByteArray(maxBytes + 1)
    var size = 0
    while (size < buffer.size) {
        val n = stream.read(buffer, size, buffer.size - size)
        if (n < 0) break
        size += n
    }
    return buffer.copyOf(minOf(size, maxBytes)) to (size > maxBytes)
}

/** Only a byte limit may leave an incomplete UTF-8 sequence at the end. */
internal fun decodeBoundedUtf8(bytes: ByteArray, truncated: Boolean): String? {
    val output = CharBuffer.allocate(bytes.size)
    val status = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes), output, !truncated)
    if (!status.isUnderflow) return null
    return String(output.array(), 0, output.position())
}
