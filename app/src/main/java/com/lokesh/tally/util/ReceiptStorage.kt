package com.lokesh.tally.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Stores receipt/bill photos privately inside `filesDir/receipts/` compressed to ~60-95 KB WebP.
 * Keeps years of historical receipts crisp and readable while consuming minimal local storage.
 */
object ReceiptStorage {

    fun receiptsDir(context: Context): File =
        File(context.filesDir, "receipts").apply { if (!exists()) mkdirs() }

    fun resolveFile(context: Context, relativeName: String?): File? {
        if (relativeName.isNullOrBlank()) return null
        val safeName = File(relativeName).name
        val f = File(receiptsDir(context), safeName)
        return if (f.exists()) f else null
    }

    fun createTempCameraUri(context: Context): Pair<File, Uri> {
        val dir = File(context.cacheDir, "camera_tmp").apply { if (!exists()) mkdirs() }
        val file = File(dir, "capture_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return file to uri
    }

    internal fun exifOrientationTransform(orientation: Int): Pair<Float, Boolean> = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f to false
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f to false
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f to false
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> 0f to true
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180f to true
        ExifInterface.ORIENTATION_TRANSPOSE -> 90f to true
        ExifInterface.ORIENTATION_TRANSVERSE -> 270f to true
        else -> 0f to false
    }

    suspend fun importAndCompressWebP(context: Context, sourceUri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val exifOrientation = runCatching {
                context.contentResolver.openInputStream(sourceUri)?.use { inp ->
                    ExifInterface(inp).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                }
            }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(sourceUri)?.use {
                BitmapFactory.decodeStream(it, null, boundsOpts)
            }
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return@runCatching null

            val maxEdge = 1280
            var sample = 1
            while (max(boundsOpts.outWidth / sample, boundsOpts.outHeight / sample) > maxEdge * 2) {
                sample *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = context.contentResolver.openInputStream(sourceUri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return@runCatching null

            val longest = max(decoded.width, decoded.height)
            val scaled = if (longest > maxEdge) {
                val ratio = maxEdge.toFloat() / longest.toFloat()
                val w = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val h = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, w, h, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else decoded

            val (rotateDegrees, flipHorizontal) = exifOrientationTransform(exifOrientation)
            val oriented = if (rotateDegrees != 0f || flipHorizontal) {
                val matrix = Matrix().apply {
                    if (flipHorizontal) postScale(-1f, 1f)
                    if (rotateDegrees != 0f) postRotate(rotateDegrees)
                }
                Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, matrix, true).also {
                    if (it !== scaled) scaled.recycle()
                }
            } else scaled

            val fileName = "rcpt_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.webp"
            val outFile = File(receiptsDir(context), fileName)
            FileOutputStream(outFile).use { out ->
                @Suppress("DEPRECATION")
                val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    Bitmap.CompressFormat.WEBP
                }
                oriented.compress(fmt, 76, out)
            }
            oriented.recycle()
            fileName
        }.getOrNull()
    }

    fun deleteIfUnused(context: Context, relativeName: String?) {
        if (relativeName.isNullOrBlank()) return
        val safeName = File(relativeName).name
        runCatching { File(receiptsDir(context), safeName).delete() }
    }

    fun totalReceiptsBytes(context: Context): Pair<Int, Long> {
        val files = receiptsDir(context).listFiles()?.filter { it.isFile } ?: emptyList()
        return files.size to files.sumOf { it.length() }
    }
}
