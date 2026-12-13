package com.omni.bridge.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Semaphore

/**
 * Thumbnail engine that generates and caches WebP thumbnails for images and videos.
 * Video frame extraction is guarded by a Semaphore(permits = 2) so scrolling large folders
 * never exhausts system decoder resources.
 */
class WebpThumbnailEngine(
    private val maxPx: Int = THUMBNAIL_MAX_PX,
    cacheSizeBytes: Int = THUMBNAIL_CACHE_BYTES
) {
    private val thumbnailCache = object : LruCache<String, ByteArray>(cacheSizeBytes) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    private val videoExtractionSemaphore = Semaphore(2)

    fun getThumbnailBytes(file: File, mime: String): ByteArray? {
        if (!file.exists() || !file.isFile) return null
        if (!mime.startsWith("image/") && !mime.startsWith("video/")) return null

        val cacheKey = "${file.canonicalPath}:${file.lastModified()}:${file.length()}"
        val cached = thumbnailCache.get(cacheKey)
        if (cached != null) return cached

        val generated = runCatching {
            generateWebpThumbnail(file, mime)
        }.getOrNull() ?: return null

        thumbnailCache.put(cacheKey, generated)
        return generated
    }

    fun clearCache() {
        thumbnailCache.evictAll()
    }

    /**
     * Renders page 1 of [pdfFile] to [outWebp] using Android's built-in [PdfRenderer]
     * with zero external PDF dependencies, recycling the bitmap in `try/finally`.
     */
    fun renderPdfPageOneWebp(pdfFile: File, outWebp: File, maxWidthPx: Int = 360): Boolean {
        if (!pdfFile.exists() || !pdfFile.isFile || maxWidthPx <= 0) return false
        return runCatching {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (renderer.pageCount <= 0) return false
                    renderer.openPage(0).use { page ->
                        val pageW = page.width.coerceAtLeast(1)
                        val pageH = page.height.coerceAtLeast(1)
                        val targetW = maxWidthPx.coerceAtLeast(1)
                        val targetH = ((pageH.toFloat() / pageW.toFloat()) * targetW).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        try {
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            outWebp.parentFile?.mkdirs()
                            @Suppress("DEPRECATION")
                            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                Bitmap.CompressFormat.WEBP_LOSSY
                            } else {
                                Bitmap.CompressFormat.WEBP
                            }
                            FileOutputStream(outWebp).use { fos ->
                                bmp.compress(format, 75, fos)
                            }
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                }
            }
        }.getOrDefault(false)
    }

    private fun generateWebpThumbnail(file: File, mime: String): ByteArray? {
        val bitmap: Bitmap = if (mime.startsWith("image/")) {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
            var sampleSize = 1
            while ((boundsOpts.outWidth / sampleSize) > maxPx * 2 ||
                (boundsOpts.outHeight / sampleSize) > maxPx * 2
            ) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
            scaleBitmapMax(decoded, maxPx)
        } else {
            videoExtractionSemaphore.acquire()
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.frameAtTime
                    ?: return null
                scaleBitmapMax(frame, maxPx)
            } finally {
                runCatching { retriever.release() }
                videoExtractionSemaphore.release()
            }
        }

        val out = ByteArrayOutputStream()
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, 70, out)
        if (!bitmap.isRecycled) bitmap.recycle()
        return out.toByteArray()
    }

    private fun scaleBitmapMax(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDim && h <= maxDim) return src
        val ratio = minOf(maxDim.toFloat() / w.toFloat(), maxDim.toFloat() / h.toFloat())
        val dstW = (w * ratio).toInt().coerceAtLeast(1)
        val dstH = (h * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, dstW, dstH, true)
        if (scaled !== src && !src.isRecycled) src.recycle()
        return scaled
    }

    companion object {
        const val THUMBNAIL_MAX_PX = 320
        const val THUMBNAIL_CACHE_BYTES = 16 * 1024 * 1024
    }
}
