package org.example.patchwork.shell.attachments

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.Closeable
import java.nio.ByteBuffer

private const val PAGE_WIDTH = 1600
private const val MAX_PAGE_HEIGHT = 4800
private const val MAX_IMAGE_SIDE = 4096
private const val MAX_IMAGE_PIXELS = 8_000_000L

/** A private file that is open on screen. It is in memory only and gone after [close]. */
interface OpenFile : Closeable {
    val pages: Int
    /** Draws one page. Throws after [close]. */
    fun page(index: Int): ImageBitmap
}

/** Opens what the server sent. The bytes decide how, not the name or type that came with them. */
fun openFile(context: Context, bytes: ByteArray): OpenFile =
    if (contentType(bytes) == PDF) MemoryPdf(context, bytes) else MemoryImage(bytes)

private class MemoryImage(bytes: ByteArray) : OpenFile {
    private var image: ImageBitmap? = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
        var sample = 1
        while (maxOf(info.size.width, info.size.height) / sample > MAX_IMAGE_SIDE ||
            info.size.width.toLong() * info.size.height / (sample * sample) > MAX_IMAGE_PIXELS) sample *= 2
        decoder.setTargetSampleSize(sample)
    }.asImageBitmap()

    override val pages = 1
    @Synchronized override fun page(index: Int) = checkNotNull(image)
    @Synchronized override fun close() { image = null }
}

/**
 * Android's PDF renderer reads from a file descriptor. This one is answered from memory, so the PDF is
 * never written to the phone or handed to another app. The renderer runs no scripts and follows no links.
 */
private class MemoryPdf(context: Context, bytes: ByteArray) : OpenFile {
    private val renderer: PdfRenderer

    init {
        // The answers need their own thread: the one that draws waits for them.
        val thread = HandlerThread("private-pdf").apply { start() }
        val source = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = bytes.size.toLong()
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                val count = minOf(size.toLong(), bytes.size - offset).coerceAtLeast(0).toInt()
                if (count > 0) System.arraycopy(bytes, offset.toInt(), data, 0, count)
                return count
            }
            override fun onRelease() { thread.quitSafely() }
        }
        val descriptor = try {
            context.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, source, Handler(thread.looper))
        } catch (error: Exception) { thread.quitSafely(); throw error }
        renderer = try { PdfRenderer(descriptor) } catch (error: Exception) { descriptor.close(); throw error }
    }

    override val pages = renderer.pageCount

    @Synchronized override fun page(index: Int): ImageBitmap = renderer.openPage(index).use { page ->
        val scale = minOf(PAGE_WIDTH / page.width.toFloat(), MAX_PAGE_HEIGHT / page.height.toFloat())
        val bitmap = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        bitmap.asImageBitmap()
    }

    // Closes the descriptor too, which ends the thread.
    @Synchronized override fun close() = renderer.close()
}
