package com.example.wgrelay

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ConnectionShare(val title: String, val text: String, val qr: String = text)

fun shareText(context: Context, share: ConnectionShare) {
    val intent = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, share.title)
        .putExtra(Intent.EXTRA_TEXT, share.text)
    context.startActivity(Intent.createChooser(intent, share.title))
}

fun wifiConnection(ssid: String, passphrase: String?): ConnectionShare {
    fun encode(value: String) = buildString {
        for (char in value) {
            if (char in "\\;,:\"") append('\\')
            append(char)
        }
    }

    val credentials = if (passphrase.isNullOrEmpty()) "T:nopass;" else "T:WPA;P:${encode(passphrase)};"
    return ConnectionShare(
        title = "Join hotspot",
        text = "Wi-Fi network: $ssid" + passphrase?.let { "\nPassphrase: $it" }.orEmpty(),
        qr = "WIFI:${credentials}S:${encode(ssid)};;",
    )
}

@Composable
fun QrDialog(share: ConnectionShare, dismiss: () -> Unit, save: (Bitmap) -> Unit) {
    val bitmap = remember(share.qr) {
        runCatching { qrBitmap(share.qr) }.getOrNull()
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(share.title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (bitmap == null) {
                    Text("This profile is too large for a single QR code. Share it as text.")
                } else {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "${share.title} QR code",
                        modifier = Modifier.sizeIn(maxWidth = 288.dp, maxHeight = 288.dp)
                            .background(Color.White).padding(4.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Done") } },
        dismissButton = {
            if (bitmap != null) TextButton(onClick = { save(bitmap) }) { Text("Share QR image") }
        },
    )
}

suspend fun shareQr(context: Context, title: String, bitmap: Bitmap) {
    val uri = withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "connection_codes").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1_000
        folder.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        val file = File.createTempFile("connection-", ".png", folder)
        file.outputStream().use { stream -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) }
        FileProvider.getUriForFile(context, "${context.packageName}.share", file)
    }
    val intent = Intent(Intent.ACTION_SEND)
        .setType("image/png")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        .apply { clipData = ClipData.newRawUri(title, uri) }
    context.startActivity(Intent.createChooser(intent, title))
}

private fun qrBitmap(content: String): Bitmap {
    val matrix = QRCodeWriter().encode(
        content, BarcodeFormat.QR_CODE, 700, 700,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.CHARACTER_SET to "UTF-8"),
    )
    val pixels = IntArray(matrix.width * matrix.height) { pixel ->
        if (matrix[pixel % matrix.width, pixel / matrix.width]) android.graphics.Color.BLACK
        else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}
