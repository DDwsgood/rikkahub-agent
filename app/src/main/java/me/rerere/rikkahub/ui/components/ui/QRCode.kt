package me.rerere.rikkahub.ui.components.ui

import android.content.ClipData
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R

internal fun encodeQrCode(value: String, size: Int): BitMatrix? {
    if (value.isEmpty() || value.length > 7089 || size <= 0) return null
    return try {
        QRCodeWriter().encode(
            value, BarcodeFormat.QR_CODE, size, size,
            mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"),
        )
    } catch (_: WriterException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

@Composable
fun QRCode(
    value: String,
    modifier: Modifier = Modifier,
    size: Int = 512,
    color: Color = Color.Unspecified,
    backgroundColor: Color = Color.Unspecified
) {
    val actualColor = color.takeOrElse { MaterialTheme.colorScheme.secondary }
    val actualBackgroundColor = backgroundColor.takeOrElse { Color.Transparent }

    val bitMatrix = remember(value, size) { encodeQrCode(value, size) }
    if (bitMatrix == null) {
        val clipboard = LocalClipboard.current
        val scope = rememberCoroutineScope()
        Column(Modifier.background(Color.White).padding(8.dp)) {
            Text(
                text = stringResource(R.string.rikka_qr_fallback),
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFF18212B),
            )
            SelectionContainer {
                Text(value, color = Color(0xFF18212B), style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = {
                scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("QR", value))) }
            }) {
                Text(stringResource(R.string.copy_all), color = Color(0xFF174E84))
            }
        }
        return
    }
    val bitmap = remember(bitMatrix, actualColor, actualBackgroundColor) {
        createBitmap(bitMatrix.width, bitMatrix.height).apply {
            for (x in 0 until bitMatrix.width) {
                for (y in 0 until bitMatrix.height) {
                    this[x, y] = if (bitMatrix[x, y]) actualColor.toArgb() else actualBackgroundColor.toArgb()
                }
            }
        }
    }
    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = stringResource(R.string.accessibility_qr_code_value, value),
        modifier = modifier
    )
}
