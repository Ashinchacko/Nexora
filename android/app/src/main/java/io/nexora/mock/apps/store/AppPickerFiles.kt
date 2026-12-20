package io.nexora.mock.apps.store

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import io.nexora.mock.apps.data.LocalAppMetadata
import io.nexora.mock.apps.launcher.MAX_MANIFEST_BYTES
import io.nexora.mock.apps.launcher.safeWebUrl
import io.nexora.mock.apps.launcher.validateLocalAppMetadata
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.HttpsURLConnection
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
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytesBounded(MaxIconBytes) } ?: return@runCatching null
        storeIcon(context, profileHash, bytes)
    }.getOrNull()
}

/** Explicit overlay or Internet fetch of the configured HTTPS site's own favicon. */
internal suspend fun fetchAppFavicon(context: Context, site: String, profileHash: String): String? = withContext(Dispatchers.IO) {
    runCatching {
        require(safeWebUrl(site) && profileHash.matches(Regex("[a-f0-9]{64}")))
        val origin = URI(site)
        require(origin.scheme == "https")
        val favicon = URI("https", null, origin.host, origin.port, "/favicon.ico", null, null).toURL()
        val connection = favicon.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 2_500
            connection.readTimeout = 2_500
            connection.setRequestProperty("Accept", "image/x-icon, image/vnd.microsoft.icon, image/png, image/webp, image/jpeg")
            if (connection.responseCode != 200 || connection.contentLengthLong > MaxIconBytes) return@runCatching null
            val deadline = System.nanoTime() + 3_000_000_000L
            val bytes = connection.inputStream.use { it.readBytesBounded(MaxIconBytes, deadline) }
            storeIcon(context, profileHash, embeddedPng(bytes) ?: bytes)
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}

private const val MaxIconBytes = 2 * 1024 * 1024

/** For ICO files, use the largest PNG frame and let BitmapFactory enforce raster dimensions. */
private fun embeddedPng(bytes: ByteArray): ByteArray? {
    if (bytes.size < 6) return null
    val icon = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (icon.short.toInt() != 0 || icon.short.toInt() != 1) return null
    val count = icon.short.toInt()
    if (count !in 1..64 || 6 + count * 16 > bytes.size) return null
    val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    var offset = 0
    var length = 0
    var largest = 0
    repeat(count) { index ->
        val entry = 6 + index * 16
        val width = (bytes[entry].toInt() and 0xff).let { if (it == 0) 256 else it }
        val height = (bytes[entry + 1].toInt() and 0xff).let { if (it == 0) 256 else it }
        val frameLength = icon.getInt(entry + 8)
        val frameOffset = icon.getInt(entry + 12)
        if (frameLength >= png.size && frameOffset in (6 + count * 16)..bytes.size && frameLength <= bytes.size - frameOffset &&
            width * height > largest && png.indices.all { bytes[frameOffset + it] == png[it] }) {
            largest = width * height
            offset = frameOffset
            length = frameLength
        }
    }
    return if (length == 0) null else bytes.copyOfRange(offset, offset + length)
}

private fun storeIcon(context: Context, profileHash: String, bytes: ByteArray): String? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096)
    val options = BitmapFactory.Options().apply {
        inSampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 512) inSampleSize *= 2
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    return try {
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
}

private fun java.io.InputStream.readBytesBounded(limit: Int, deadline: Long? = null): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        require(deadline == null || System.nanoTime() < deadline)
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= limit)
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
