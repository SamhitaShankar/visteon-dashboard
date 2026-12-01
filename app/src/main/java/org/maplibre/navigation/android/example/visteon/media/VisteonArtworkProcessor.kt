package org.maplibre.navigation.android.example.visteon.media

import android.graphics.Bitmap
import android.media.MediaMetadata
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

data class PreparedArtwork(
    val artworkId: String,
    val sha256Full: String,
    val bytes: ByteArray,
    val mimeType: String,
    val width: Int,
    val height: Int
)

/**
 * Resizes, JPEG-compresses, hashes, caches, chunks, and verifies album artwork payloads
 * within strict memory and Bluetooth transport size budgets.
 */
object VisteonArtworkProcessor {
    const val TARGET_MAX_DIMENSION_PX = 256
    const val FALLBACK_MAX_DIMENSION_PX = 160
    const val MAX_ARTWORK_BYTES = 24 * 1024 // 24 KB hard upper bound
    const val BLE_RAW_CHUNK_BYTES = 450
    const val RFCOMM_RAW_CHUNK_BYTES = 2048

    private val artworkCache = LruCache<String, PreparedArtwork>(4)

    fun extractBitmap(metadata: MediaMetadata?): Bitmap? {
        if (metadata == null) return null
        return metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
    }

    fun prepareArtwork(sourceBitmap: Bitmap): PreparedArtwork? {
        if (sourceBitmap.isRecycled || sourceBitmap.width <= 0 || sourceBitmap.height <= 0) {
            return null
        }

        var current = scaleBitmapToMax(sourceBitmap, TARGET_MAX_DIMENSION_PX)
        var jpegBytes = compressJpeg(current, 78)

        if (jpegBytes.size > MAX_ARTWORK_BYTES) {
            jpegBytes = compressJpeg(current, 55)
        }
        if (jpegBytes.size > MAX_ARTWORK_BYTES) {
            val smaller = scaleBitmapToMax(sourceBitmap, FALLBACK_MAX_DIMENSION_PX)
            if (current !== sourceBitmap && current !== smaller) {
                current.recycle()
            }
            current = smaller
            jpegBytes = compressJpeg(current, 50)
        }

        val width = current.width
        val height = current.height
        if (current !== sourceBitmap) {
            current.recycle()
        }

        if (jpegBytes.isEmpty() || jpegBytes.size > MAX_ARTWORK_BYTES) {
            return null
        }

        val shaFull = sha256Hex(jpegBytes)
        val artId = shaFull.take(16)
        val prepared = PreparedArtwork(
            artworkId = artId,
            sha256Full = shaFull,
            bytes = jpegBytes,
            mimeType = "image/jpeg",
            width = width,
            height = height
        )
        artworkCache.put(artId, prepared)
        return prepared
    }

    fun getCached(artworkId: String): PreparedArtwork? = artworkCache.get(artworkId)

    fun clearCache() {
        artworkCache.evictAll()
    }

    /**
     * Splits raw compressed artwork bytes into Base64 chunks safe for the active transport.
     */
    fun chunkArtworkBytes(bytes: ByteArray, maxRawChunkBytes: Int): List<String> {
        if (bytes.isEmpty()) return emptyList()
        val chunkCount = ceil(bytes.size.toDouble() / maxRawChunkBytes).toInt()
        val result = ArrayList<String>(chunkCount)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + maxRawChunkBytes, bytes.size)
            val slice = bytes.copyOfRange(offset, end)
            result.add(encodeBase64(slice))
            offset = end
        }
        return result
    }

    fun encodeBase64(input: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val b1 = if (i + 1 < input.size) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < input.size) input[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(alphabet[(triple ushr 18) and 0x3F])
            out.append(alphabet[(triple ushr 12) and 0x3F])
            out.append(if (i + 1 < input.size) alphabet[(triple ushr 6) and 0x3F] else '=')
            out.append(if (i + 2 < input.size) alphabet[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    fun decodeBase64(input: String): ByteArray {
        val clean = input.trim()
        require(clean.length % 4 == 0) { "Invalid Base64 length" }
        if (clean.isEmpty()) return ByteArray(0)
        val padding = clean.takeLast(2).count { it == '=' }
        val outLen = (clean.length / 4) * 3 - padding
        val out = ByteArray(outLen)
        var outIdx = 0
        var i = 0
        while (i < clean.length) {
            val c0 = base64Char(clean[i])
            val c1 = base64Char(clean[i + 1])
            val c2 = if (clean[i + 2] == '=') 0 else base64Char(clean[i + 2])
            val c3 = if (clean[i + 3] == '=') 0 else base64Char(clean[i + 3])
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (outIdx < outLen) out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
            if (outIdx < outLen) out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
            if (outIdx < outLen) out[outIdx++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private fun base64Char(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> ch - 'a' + 26
        in '0'..'9' -> ch - '0' + 52
        '+' -> 62
        '/' -> 63
        else -> throw IllegalArgumentException("Invalid Base64 char: $ch")
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    private fun scaleBitmapToMax(bitmap: Bitmap, maxDim: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= maxDim && h <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / max(w, h).toFloat()
        val targetW = max(1, (w * ratio).roundToInt())
        val targetH = max(1, (h * ratio).roundToInt())
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }
}

/**
 * Reference artwork reassembler used for local protocol verification and unit tests
 * (mirrors the exact validation expected on the Raspberry Pi receiver).
 */
class ArtworkTransferReassembler {
    private var expectedArtId: String? = null
    private var expectedBytes: Int = 0
    private var expectedChunks: Int = 0
    private var expectedSha256: String? = null
    private var chunks: Array<ByteArray?> = emptyArray()
    private var receivedCount: Int = 0

    @Synchronized
    fun onMeta(artworkId: String, totalBytes: Int, totalChunks: Int, sha256Full: String): Boolean {
        if (artworkId.isBlank() || totalBytes <= 0 || totalBytes > VisteonArtworkProcessor.MAX_ARTWORK_BYTES || totalChunks <= 0) {
            reset()
            return false
        }
        expectedArtId = artworkId
        expectedBytes = totalBytes
        expectedChunks = totalChunks
        expectedSha256 = sha256Full
        chunks = arrayOfNulls(totalChunks)
        receivedCount = 0
        return true
    }

    @Synchronized
    fun onChunk(artworkId: String, sequence: Int, totalChunks: Int, base64Data: String): Boolean {
        if (artworkId != expectedArtId || totalChunks != expectedChunks || sequence !in 0 until expectedChunks) {
            return false
        }
        if (chunks[sequence] != null) {
            return false
        }
        val decoded = try {
            VisteonArtworkProcessor.decodeBase64(base64Data)
        } catch (_: IllegalArgumentException) {
            return false
        }
        chunks[sequence] = decoded
        receivedCount++
        return true
    }

    @Synchronized
    fun onEnd(artworkId: String, status: String): Result<ByteArray> {
        if (artworkId != expectedArtId) {
            return Result.failure(IllegalStateException("Unexpected art_id on end: $artworkId"))
        }
        if (status != "COMPLETE") {
            reset()
            return Result.failure(IllegalStateException("Transfer ended with status=$status"))
        }
        if (receivedCount != expectedChunks) {
            reset()
            return Result.failure(IllegalStateException("Missing artwork chunks: $receivedCount/$expectedChunks"))
        }
        val combined = ByteArray(expectedBytes)
        var cursor = 0
        for (part in chunks) {
            val bytes = part ?: run {
                reset()
                return Result.failure(IllegalStateException("Null artwork chunk"))
            }
            if (cursor + bytes.size > combined.size) {
                reset()
                return Result.failure(IllegalStateException("Reassembled artwork exceeds declared byte size"))
            }
            bytes.copyInto(combined, destinationOffset = cursor)
            cursor += bytes.size
        }
        if (cursor != expectedBytes) {
            reset()
            return Result.failure(IllegalStateException("Artwork byte size mismatch ($cursor != $expectedBytes)"))
        }
        val actualSha = VisteonArtworkProcessor.sha256Hex(combined)
        if (actualSha != expectedSha256) {
            reset()
            return Result.failure(IllegalStateException("Artwork SHA-256 mismatch"))
        }
        reset()
        return Result.success(combined)
    }

    @Synchronized
    fun reset() {
        expectedArtId = null
        expectedBytes = 0
        expectedChunks = 0
        expectedSha256 = null
        chunks = emptyArray()
        receivedCount = 0
    }
}
