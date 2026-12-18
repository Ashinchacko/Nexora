package io.nexora.mock.apps.store

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import io.nexora.mock.apps.data.LocalAppMetadata
import io.nexora.mock.apps.launcher.MAX_MANIFEST_BYTES
import io.nexora.mock.apps.launcher.validateLocalAppMetadata
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun appIconProfileHash(profileId: String): String = MessageDigest.getInstance("SHA-256")
    .digest(profileId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** SAF metadata only, except the explicitly bounded demo JSON manifest. Never retain the URI. */
internal suspend fun readPickedApp(context: Context, uri: Uri): LocalAppMetadata? = withContext(Dispatchers.IO) {
    runCatching {
        require(uri.scheme == "content")
        var name: String? = null
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.getString(0)
                if (!cursor.isNull(1)) size = cursor.getLong(1)
            }
        }
        val displayName = name ?: return@runCatching null
        val bytes = if (displayName.endsWith(".json", true) && size in 1..MAX_MANIFEST_BYTES.toLong()) {
            context.contentResolver.openInputStream(uri)?.use { it.readBytesBounded(MAX_MANIFEST_BYTES) }
        } else null
        validateLocalAppMetadata(displayName, size, context.contentResolver.getType(uri), bytes)
    }.getOrNull()
}

/** Copy only a bounded raster image into profile-private storage; no provider grants persisted. */
internal suspend fun copyPickedAppIcon(context: Context, uri: Uri, profileHash: String): String? = withContext(Dispatchers.IO) {
    runCatching {
        require(uri.scheme == "content" && profileHash.matches(Regex("[a-f0-9]{64}")))
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytesBounded(2 * 1024 * 1024) } ?: return@runCatching null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 512) inSampleSize *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return@runCatching null
        try {
            val scale = minOf(1f, 256f / maxOf(bitmap.width, bitmap.height))
            val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true)
            try {
                val directory = File(context.filesDir, "app-icons/$profileHash")
                require(directory.mkdirs() || directory.isDirectory)
                // Bound retained icons even when a form is abandoned repeatedly.
                require(directory.listFiles().orEmpty().size < 128)
                val name = "${UUID.randomUUID()}.png"
                File(directory, name).outputStream().use { require(scaled.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                "local-icon:$profileHash/$name"
            } finally { if (scaled !== bitmap) scaled.recycle() }
        } finally { bitmap.recycle() }
    }.getOrNull()
}

private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= limit)
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
