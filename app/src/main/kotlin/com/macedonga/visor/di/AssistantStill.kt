package com.macedonga.visor.di

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.macedonga.visor.core.connection.Shutter
import com.macedonga.visor.core.media.MediaImport
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A full-resolution photo for the assistant: press the shutter, import that one capture, scale it to 1600 px. */
class AssistantStill(
    private val context: Context,
    private val shutter: Shutter,
    private val media: MediaImport,
) {
    private val lock = Mutex()

    suspend fun take(log: (String) -> Unit): ByteArray? = lock.withLock {
        try {
            capture(log)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            log("Full still: failed: ${e.message}")
            null
        }
    }

    private suspend fun capture(log: (String) -> Unit): ByteArray? {
        val known = media.captures.value.mapTo(HashSet()) { it.handle }
        if (!shutter.photo()) {
            log("Full still: the glasses did not take the photo")
            return null
        }
        suspend fun newPhoto(ms: Long) = withTimeoutOrNull(ms) {
            media.captures.first { list -> list.any { it.handle !in known && it.isMedia && !it.isVideo } }
                .first { it.handle !in known && it.isMedia && !it.isVideo }
        }
        val taken = newPhoto(4_000L) ?: run {
            media.refresh()
            newPhoto(5_000L)
        }
        if (taken == null) {
            log("Full still: the photo did not show up on the glasses")
            return null
        }
        val imported = coroutineScope {
            // Listen before asking, so a quick import is not missed.
            val done = async(start = CoroutineStart.UNDISPATCHED) { media.imported.first { it == taken.handle } }
            media.import(listOf(taken))
            val ok = withTimeoutOrNull(25_000L) { done.await() } != null
            done.cancel()
            ok
        }
        // The index may trail the event by a moment.
        val kept = if (imported) {
            withTimeoutOrNull(2_000L) {
                while (media.index.entries.value[taken.handle] == null) delay(100L)
                media.index.entries.value[taken.handle]
            }
        } else {
            null
        }
        if (kept == null) {
            log("Full still: import did not finish in time")
            return null
        }
        return withContext(Dispatchers.IO) {
            try {
                val source = ImageDecoder.createSource(context.contentResolver, Uri.parse(kept.uri))
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val w = info.size.width
                    val h = info.size.height
                    val long = maxOf(w, h)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    if (long > 1600) decoder.setTargetSize(w * 1600 / long, h * 1600 / long)
                    log("Full still: original ${w}x$h")
                }
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                if (out.size() > 1_900_000) {
                    out.reset()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 76, out)
                }
                bitmap.recycle()
                val bytes = out.toByteArray()
                log("Full still: encoded 1600px (${bytes.size / 1000} KB)")
                bytes
            } finally {
                runCatching { context.contentResolver.delete(Uri.parse(kept.uri), null, null) }
                runCatching { media.index.remove(taken.handle) }
                runCatching { media.index.dismiss(taken.handle) }
                log("Full still: deleted temp gallery copy ${taken.handle}")
            }
        }
    }
}
