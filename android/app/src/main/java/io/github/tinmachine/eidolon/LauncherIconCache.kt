package io.github.tinmachine.eidolon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Bytes are shared within a host only when their verified digests are identical. */
internal object LauncherIconCache {
    private const val MaxIconBytes = 8192
    private const val MaxIcons = 256
    private val digest = Regex("[0-9a-f]{64}")
    private fun directory(context: Context) = File(context.cacheDir, "launcher-icons")
    private fun scope(host: String) = LinuxStorageIdentity.sha256(host.toByteArray())
    private fun cacheFiles(dir: File) = dir.listFiles()?.filter {
        it.isFile && it.name.length == 129 && it.name[64] == '-'
    }.orEmpty()

    @Synchronized fun knownTermuxIcons(context: Context): List<String> =
        cacheFiles(directory(context)).asSequence()
            .filter { it.name.startsWith(scope(LauncherSource.TERMUX.profile) + "-") && it.length() in 1..MaxIconBytes.toLong() }
            .sortedByDescending(File::lastModified).map { it.name.substringAfter('-') }
            .filter(digest::matches).take(128).toList()

    @Synchronized fun read(context: Context, host: String, hash: String, encoded: String?): Bitmap? {
        if (!digest.matches(hash)) return null
        return try {
            val dir = directory(context)
            val file = File(dir, scope(host) + "-" + hash)
            val cached = if (file.length() in 1..MaxIconBytes.toLong()) file.readBytes() else null
            if (cached != null) {
                decode(cached, hash)?.let {
                    file.setLastModified(System.currentTimeMillis())
                    return it
                }
                file.delete()
            }
            if (encoded == null || encoded.length > 10_924) return null
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            val icon = decode(bytes, hash) ?: return null
            if (!dir.isDirectory && !dir.mkdirs()) return icon
            val temp = File.createTempFile("icon-", ".tmp", dir)
            try {
                temp.writeBytes(bytes)
                if (temp.renameTo(file)) {
                    cacheFiles(dir).sortedByDescending(File::lastModified).drop(MaxIcons).forEach { it.delete() }
                }
            } finally {
                temp.delete()
            }
            icon
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun decode(bytes: ByteArray, hash: String): Bitmap? {
        if (bytes.size > MaxIconBytes || LinuxStorageIdentity.sha256(bytes) != hash) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType != "image/png" || options.outWidth !in 1..256 || options.outHeight !in 1..256) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }
}

@Composable
internal fun LauncherAppIcon(source: LauncherSource, state: LauncherUi, entry: LauncherEntry, host: String = launcherSourceKey(source)) {
    val context = LocalContext.current.applicationContext
    val hash = entry.iconHash
    key(launcherAppKey(source, state, entry, host), hash) {
        val bitmap by produceState<Bitmap?>(null, entry.iconPng) {
            value = hash?.let { withContext(Dispatchers.IO) { LauncherIconCache.read(context, host, it, entry.iconPng) } }
        }
        val icon = bitmap
        if (icon == null) Text(launcherIcon(entry.icon))
        else Image(icon.asImageBitmap(), contentDescription = null, modifier = Modifier.size(24.dp))
    }
}
