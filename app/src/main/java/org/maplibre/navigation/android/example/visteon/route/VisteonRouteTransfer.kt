package org.maplibre.navigation.android.example.visteon.route

import org.maplibre.navigation.android.example.visteon.ble.BleRouteChunkPayload
import org.maplibre.navigation.android.example.visteon.ble.BleRouteEndPayload
import org.maplibre.navigation.android.example.visteon.ble.BleRouteMetaPayload
import org.maplibre.navigation.android.example.visteon.media.VisteonArtworkProcessor
import org.maplibre.navigation.core.models.DirectionsRoute
import kotlin.math.ceil

data class PreparedRouteSnapshot(
    val sessionId: String,
    val routeId: String,
    val revision: Int,
    val encoding: String = VisteonRouteProcessor.POLYLINE_ENCODING_NAME,
    val precision: Int = VisteonRouteProcessor.POLYLINE_PRECISION,
    val polyline: String,
    val utf8Bytes: ByteArray,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double,
    val originLatitude: Double?,
    val originLongitude: Double?,
    val destinationLatitude: Double?,
    val destinationLongitude: Double?,
    val destinationName: String?,
    val isSimulated: Boolean,
    val sha256Full: String,
    val timestampMs: Long
) {
    val totalBytes: Int get() = utf8Bytes.size

    fun transferKey(): String = "$sessionId|$routeId|$revision"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PreparedRouteSnapshot) return false
        return sessionId == other.sessionId &&
            routeId == other.routeId &&
            revision == other.revision &&
            sha256Full == other.sha256Full
    }

    override fun hashCode(): Int {
        var result = sessionId.hashCode()
        result = 31 * result + routeId.hashCode()
        result = 31 * result + revision
        result = 31 * result + sha256Full.hashCode()
        return result
    }
}

enum class RouteTransferState {
    IDLE,
    UNAVAILABLE,
    IN_PROGRESS,
    COMPLETE,
    CANCELED,
    SUPERSEDED,
    CLEARED,
    ERROR
}

data class RouteTransferProgress(
    val state: RouteTransferState = RouteTransferState.IDLE,
    val sessionId: String? = null,
    val routeId: String? = null,
    val revision: Int = 0,
    val encoding: String = VisteonRouteProcessor.POLYLINE_ENCODING_NAME,
    val precision: Int = VisteonRouteProcessor.POLYLINE_PRECISION,
    val totalBytes: Int = 0,
    val chunksSent: Int = 0,
    val totalChunks: Int = 0,
    val routeDistanceMeters: Double? = null,
    val routeDurationSeconds: Double? = null,
    val message: String = "No active route"
)

/**
 * Extracts authoritative MapLibre/Valhalla route geometry, assigns deterministic route identity,
 * chunks UTF-8 polyline6 geometry into bounded payloads, and validates SHA-256 reconstruction.
 */
object VisteonRouteProcessor {

    const val POLYLINE_ENCODING_NAME = "polyline6"
    const val POLYLINE_PRECISION = 6
    const val MAX_ROUTE_GEOMETRY_BYTES = 512 * 1024 // 512 KB bounded safety cap
    const val BLE_RAW_ROUTE_CHUNK_BYTES = 450
    const val RFCOMM_RAW_ROUTE_CHUNK_BYTES = 2048
    const val MAX_DEST_NAME_WIRE_CHARS = 80

    fun prepareFromDirectionsRoute(
        sessionId: String,
        revision: Int,
        route: DirectionsRoute,
        destinationName: String? = null,
        destinationLat: Double? = null,
        destinationLon: Double? = null,
        originLatFallback: Double? = null,
        originLonFallback: Double? = null,
        isSimulated: Boolean = false,
        timestampMs: Long = System.currentTimeMillis()
    ): PreparedRouteSnapshot? {
        val rawPolyline = route.geometry.trim()
        if (rawPolyline.isEmpty()) return null

        val utf8Bytes = rawPolyline.encodeToByteArray()
        if (utf8Bytes.isEmpty() || utf8Bytes.size > MAX_ROUTE_GEOMETRY_BYTES) return null

        val optCoords = route.routeOptions?.coordinates
        val firstStepLoc = route.legs.firstOrNull()?.steps?.firstOrNull()?.maneuver?.location
        val lastStepLoc = route.legs.lastOrNull()?.steps?.lastOrNull()?.maneuver?.location

        val originLat = optCoords?.firstOrNull()?.latitude ?: originLatFallback ?: firstStepLoc?.latitude
        val originLon = optCoords?.firstOrNull()?.longitude ?: originLonFallback ?: firstStepLoc?.longitude
        val destLat = destinationLat ?: optCoords?.lastOrNull()?.latitude ?: lastStepLoc?.latitude
        val destLon = destinationLon ?: optCoords?.lastOrNull()?.longitude ?: lastStepLoc?.longitude

        val shaFull = VisteonArtworkProcessor.sha256Hex(utf8Bytes)
        val routeId = shaFull.take(16)
        val cleanDest = destinationName?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_DEST_NAME_WIRE_CHARS)

        return PreparedRouteSnapshot(
            sessionId = sessionId,
            routeId = routeId,
            revision = revision.coerceAtLeast(1),
            encoding = POLYLINE_ENCODING_NAME,
            precision = POLYLINE_PRECISION,
            polyline = rawPolyline,
            utf8Bytes = utf8Bytes,
            totalDistanceMeters = route.distance.coerceAtLeast(0.0),
            totalDurationSeconds = route.duration.coerceAtLeast(0.0),
            originLatitude = originLat,
            originLongitude = originLon,
            destinationLatitude = destLat,
            destinationLongitude = destLon,
            destinationName = cleanDest,
            isSimulated = isSimulated,
            sha256Full = shaFull,
            timestampMs = timestampMs
        )
    }

    fun chunkRouteBytes(bytes: ByteArray, maxRawChunkBytes: Int): List<String> {
        return VisteonArtworkProcessor.chunkArtworkBytes(bytes, maxRawChunkBytes)
    }
}

/**
 * Bounded reference route receiver/reassembler validating metadata, ordered chunks,
 * stale/superseded/duplicate rejection, explicit clearing, and SHA-256 integrity.
 */
class RouteTransferReassembler(
    private val maxCompletedHistory: Int = 32
) {
    sealed class Result {
        data class AcceptedMeta(val sessionId: String, val routeId: String, val revision: Int) : Result()
        data class AcceptedChunk(val sequence: Int, val receivedCount: Int, val totalChunks: Int) : Result()
        data class Complete(
            val sessionId: String,
            val routeId: String,
            val revision: Int,
            val encoding: String,
            val precision: Int,
            val polyline: String,
            val meta: BleRouteMetaPayload
        ) : Result()
        data class Terminal(val sessionId: String, val routeId: String, val revision: Int, val status: String) : Result()
        data class Cleared(val sessionId: String?, val reason: String) : Result()
        data class Rejected(val reason: String) : Result()
    }

    private var activeMeta: BleRouteMetaPayload? = null
    private var activeChunks: Array<ByteArray?>? = null
    private var receivedCount: Int = 0
    private var receivedBytes: Int = 0

    private var activeCommittedKey: String? = null
    private var activeCommittedRevisionBySession: MutableMap<String, Int> = HashMap()
    private val completedOrCanceledKeys = ArrayDeque<String>()

    fun currentCommittedKey(): String? = activeCommittedKey

    fun onMetaReceived(meta: BleRouteMetaPayload): Result {
        if (meta.sessionId.isBlank() || meta.routeId.isBlank() || meta.revision <= 0) {
            return Result.Rejected("Invalid route session/id/revision")
        }
        if (meta.totalBytes <= 0 || meta.totalBytes > VisteonRouteProcessor.MAX_ROUTE_GEOMETRY_BYTES) {
            return Result.Rejected("Route bytes out of bounds: ${meta.totalBytes}")
        }
        if (meta.totalChunks <= 0) {
            return Result.Rejected("Invalid totalChunks: ${meta.totalChunks}")
        }
        val key = "${meta.sessionId}|${meta.routeId}|${meta.revision}"
        val highestRev = activeCommittedRevisionBySession[meta.sessionId] ?: 0
        if (meta.revision < highestRev) {
            return Result.Rejected("Stale route revision ${meta.revision} < $highestRev")
        }
        if (completedOrCanceledKeys.contains(key)) {
            return Result.Rejected("Duplicate terminal route key $key")
        }

        val expectedMaxChunks = ceil(meta.totalBytes.toDouble() / meta.maxChunkBytes.coerceAtLeast(1)).toInt()
        if (meta.totalChunks < expectedMaxChunks) {
            return Result.Rejected("Chunk count ${meta.totalChunks} inconsistent with bytes=${meta.totalBytes}")
        }

        // Newer meta supersedes any incomplete previous transfer
        activeMeta = meta
        activeChunks = arrayOfNulls(meta.totalChunks)
        receivedCount = 0
        receivedBytes = 0
        return Result.AcceptedMeta(meta.sessionId, meta.routeId, meta.revision)
    }

    fun onChunkReceived(chunk: BleRouteChunkPayload): Result {
        val meta = activeMeta ?: return Result.Rejected("No active route_meta for chunk ${chunk.sequence}")
        val chunks = activeChunks ?: return Result.Rejected("Missing active chunk buffer")

        if (chunk.sessionId != meta.sessionId || chunk.routeId != meta.routeId || chunk.revision != meta.revision) {
            return Result.Rejected(
                "Stale/mismatched chunk ${chunk.sessionId}/${chunk.routeId}#${chunk.revision} != ${meta.sessionId}/${meta.routeId}#${meta.revision}"
            )
        }
        if (chunk.totalChunks != meta.totalChunks || chunk.sequence !in 0 until meta.totalChunks) {
            return Result.Rejected("Invalid chunk sequence ${chunk.sequence}/${chunk.totalChunks}")
        }
        if (chunks[chunk.sequence] != null) {
            return Result.Rejected("Duplicate chunk sequence ${chunk.sequence}")
        }

        val decoded = try {
            VisteonArtworkProcessor.decodeBase64(chunk.dataBase64)
        } catch (e: Exception) {
            resetInFlight()
            return Result.Rejected("Invalid Base64 chunk ${chunk.sequence}: ${e.message}")
        }

        if (decoded.isEmpty() || decoded.size > meta.maxChunkBytes || receivedBytes + decoded.size > meta.totalBytes) {
            resetInFlight()
            return Result.Rejected("Chunk size exceeded bounds")
        }

        chunks[chunk.sequence] = decoded
        receivedCount++
        receivedBytes += decoded.size
        return Result.AcceptedChunk(chunk.sequence, receivedCount, meta.totalChunks)
    }

    fun onEndReceived(end: BleRouteEndPayload): Result {
        val key = "${end.sessionId}|${end.routeId}|${end.revision}"
        val meta = activeMeta

        if (end.status != "COMPLETE") {
            if (meta != null && meta.sessionId == end.sessionId && meta.routeId == end.routeId && meta.revision == end.revision) {
                resetInFlight()
            }
            recordTerminalKey(key)
            if (end.status == "CLEARED") {
                activeCommittedKey = null
            }
            return Result.Terminal(end.sessionId, end.routeId, end.revision, end.status)
        }

        if (meta == null || meta.sessionId != end.sessionId || meta.routeId != end.routeId || meta.revision != end.revision) {
            return Result.Rejected("Stale/unmatched route_end for $key")
        }
        val chunks = activeChunks ?: return Result.Rejected("Missing chunks for $key")
        if (receivedCount != meta.totalChunks || end.chunksSent != meta.totalChunks) {
            resetInFlight()
            return Result.Rejected("Incomplete route transfer ($receivedCount/${meta.totalChunks})")
        }
        if (receivedBytes != meta.totalBytes) {
            resetInFlight()
            return Result.Rejected("Route size mismatch $receivedBytes != ${meta.totalBytes}")
        }

        val combined = ByteArray(meta.totalBytes)
        var cursor = 0
        for (slice in chunks) {
            val data = slice ?: run {
                resetInFlight()
                return Result.Rejected("Missing chunk slot during route reconstruction")
            }
            data.copyInto(combined, destinationOffset = cursor)
            cursor += data.size
        }

        val actualSha = VisteonArtworkProcessor.sha256Hex(combined)
        if (!actualSha.equals(meta.sha256Full, ignoreCase = true)) {
            resetInFlight()
            return Result.Rejected("SHA-256 mismatch: $actualSha != ${meta.sha256Full}")
        }

        resetInFlight()
        recordTerminalKey(key)
        activeCommittedKey = key
        activeCommittedRevisionBySession[meta.sessionId] = meta.revision
        return Result.Complete(
            sessionId = meta.sessionId,
            routeId = meta.routeId,
            revision = meta.revision,
            encoding = meta.encoding,
            precision = meta.precision,
            polyline = combined.decodeToString(),
            meta = meta
        )
    }

    fun onClearReceived(sessionId: String?, reason: String): Result {
        resetInFlight()
        activeCommittedKey = null
        if (sessionId != null) {
            activeCommittedRevisionBySession.remove(sessionId)
        } else {
            activeCommittedRevisionBySession.clear()
        }
        return Result.Cleared(sessionId, reason)
    }

    fun reset() {
        resetInFlight()
        activeCommittedKey = null
        activeCommittedRevisionBySession.clear()
        completedOrCanceledKeys.clear()
    }

    private fun resetInFlight() {
        activeMeta = null
        activeChunks = null
        receivedCount = 0
        receivedBytes = 0
    }

    private fun recordTerminalKey(key: String) {
        completedOrCanceledKeys.addLast(key)
        while (completedOrCanceledKeys.size > maxCompletedHistory) {
            completedOrCanceledKeys.removeFirst()
        }
    }
}
