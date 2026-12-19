package com.nlstudio.watch6bridge.ble

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class AncsNotificationEvent(
    val eventId: Int,
    val eventFlags: Int,
    val categoryId: Int,
    val categoryCount: Int,
    val uid: Int
) {
    val isAdded: Boolean get() = eventId == EVENT_ADDED
    val isModified: Boolean get() = eventId == EVENT_MODIFIED
    val isRemoved: Boolean get() = eventId == EVENT_REMOVED
    val isPreExisting: Boolean get() = (eventFlags and FLAG_PRE_EXISTING) != 0
    val hasPositiveAction: Boolean get() = (eventFlags and FLAG_POSITIVE_ACTION) != 0
    val hasNegativeAction: Boolean get() = (eventFlags and FLAG_NEGATIVE_ACTION) != 0

    companion object {
        const val EVENT_ADDED = 0
        const val EVENT_MODIFIED = 1
        const val EVENT_REMOVED = 2

        const val CATEGORY_INCOMING_CALL = 1

        const val FLAG_SILENT = 1 shl 0
        const val FLAG_IMPORTANT = 1 shl 1
        const val FLAG_PRE_EXISTING = 1 shl 2
        const val FLAG_POSITIVE_ACTION = 1 shl 3
        const val FLAG_NEGATIVE_ACTION = 1 shl 4
    }
}

data class ParsedAncsAttributes(
    val uid: Int,
    val appId: String,
    val title: String,
    val subtitle: String,
    val message: String,
    val date: String,
    val positiveLabel: String,
    val negativeLabel: String
)

/**
 * Pure Kotlin ANCS protocol codec & deadlock-free Data Source reassembler.
 *
 * CRITICAL SPEC COMPLIANCE (Apple ANCS Table 3-5):
 * ONLY Title (1), Subtitle (2), and Message (3) take a 2-byte little-endian max-length parameter.
 * AppIdentifier (0), Date (5), PositiveActionLabel (6), and NegativeActionLabel (7) MUST NOT
 * include length bytes — otherwise iOS rejects the command with 0xA1 (Invalid Parameter).
 */
class AncsPacketAssembler {
    private data class PendingRequest(
        val expectedAttrIds: List<Int>,
        val buffer: ByteArrayOutputStream = ByteArrayOutputStream()
    )

    private val pendingByUid = mutableMapOf<Int, PendingRequest>()
    private var activeUid: Int? = null

    fun parseNotificationSource(packet: ByteArray): AncsNotificationEvent? {
        if (packet.size < 8) return null
        val eventId = packet[0].toInt() and 0xFF
        val eventFlags = packet[1].toInt() and 0xFF
        val categoryId = packet[2].toInt() and 0xFF
        val categoryCount = packet[3].toInt() and 0xFF
        val uid = ByteBuffer.wrap(packet, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return AncsNotificationEvent(eventId, eventFlags, categoryId, categoryCount, uid)
    }

    fun buildGetAttributesCommand(
        uid: Int,
        includePositiveLabel: Boolean,
        includeNegativeLabel: Boolean
    ): ByteArray {
        val attrs = mutableListOf(ATTR_APP_ID, ATTR_TITLE, ATTR_SUBTITLE, ATTR_MESSAGE, ATTR_DATE)
        if (includePositiveLabel) attrs.add(ATTR_POSITIVE_LABEL)
        if (includeNegativeLabel) attrs.add(ATTR_NEGATIVE_LABEL)

        synchronized(this) {
            pendingByUid[uid] = PendingRequest(attrs)
        }

        val out = ByteArrayOutputStream(32)
        out.write(CMD_GET_NOTIFICATION_ATTRIBUTES)
        out.write(uid and 0xFF)
        out.write((uid shr 8) and 0xFF)
        out.write((uid shr 16) and 0xFF)
        out.write((uid shr 24) and 0xFF)

        for (attr in attrs) {
            out.write(attr)
            // Apple ANCS spec: ONLY Title (1), Subtitle (2), and Message (3) take a 2-byte max length!
            val maxLen = when (attr) {
                ATTR_TITLE -> MAX_TITLE_LEN
                ATTR_SUBTITLE -> MAX_SUBTITLE_LEN
                ATTR_MESSAGE -> MAX_MESSAGE_LEN
                else -> null
            }
            if (maxLen != null) {
                out.write(maxLen and 0xFF)
                out.write((maxLen shr 8) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    fun buildPerformActionCommand(uid: Int, positive: Boolean): ByteArray {
        return byteArrayOf(
            CMD_PERFORM_NOTIFICATION_ACTION.toByte(),
            (uid and 0xFF).toByte(),
            ((uid shr 8) and 0xFF).toByte(),
            ((uid shr 16) and 0xFF).toByte(),
            ((uid shr 24) and 0xFF).toByte(),
            (if (positive) ACTION_POSITIVE else ACTION_NEGATIVE).toByte()
        )
    }

    @Synchronized
    fun cancelPending(uid: Int) {
        pendingByUid.remove(uid)
        if (activeUid == uid) {
            activeUid = null
        }
    }

    @Synchronized
    fun onDataSourceChunk(chunk: ByteArray): ParsedAncsAttributes? {
        if (chunk.isEmpty()) return null

        // Stale recovery: if a brand-new response header arrives for another pending UID while
        // the previous UID is still incomplete, discard the stalled UID and switch cleanly.
        if (chunk.size >= 5 && (chunk[0].toInt() and 0xFF) == CMD_GET_NOTIFICATION_ATTRIBUTES) {
            val headerUid = ByteBuffer.wrap(chunk, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (pendingByUid.containsKey(headerUid) && activeUid != headerUid) {
                activeUid?.let { pendingByUid.remove(it) }
                activeUid = headerUid
            }
        }

        var targetUid = activeUid
        if (targetUid == null) {
            if (chunk.size < 5 || (chunk[0].toInt() and 0xFF) != CMD_GET_NOTIFICATION_ATTRIBUTES) {
                return null
            }
            val parsedUid = ByteBuffer.wrap(chunk, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (!pendingByUid.containsKey(parsedUid)) {
                return null
            }
            targetUid = parsedUid
            activeUid = parsedUid
        }

        val req = pendingByUid[targetUid] ?: run {
            activeUid = null
            return null
        }

        // Guard against malformed / runaway streams
        if (req.buffer.size() + chunk.size > MAX_RESPONSE_BYTES) {
            pendingByUid.remove(targetUid)
            activeUid = null
            return null
        }

        req.buffer.write(chunk)

        val parsed = tryParseComplete(targetUid, req.buffer.toByteArray(), req.expectedAttrIds)
        if (parsed != null) {
            pendingByUid.remove(targetUid)
            activeUid = null
        }
        return parsed
    }

    @Synchronized
    fun reset() {
        pendingByUid.clear()
        activeUid = null
    }

    private fun tryParseComplete(
        uid: Int,
        bytes: ByteArray,
        expectedAttrIds: List<Int>
    ): ParsedAncsAttributes? {
        if (bytes.size < 5) return null
        if ((bytes[0].toInt() and 0xFF) != CMD_GET_NOTIFICATION_ATTRIBUTES) return null
        val respUid = ByteBuffer.wrap(bytes, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (respUid != uid) return null

        var offset = 5
        val values = HashMap<Int, String>(expectedAttrIds.size)
        var parsedCount = 0

        while (parsedCount < expectedAttrIds.size) {
            if (offset + 3 > bytes.size) {
                return null
            }
            val attrId = bytes[offset].toInt() and 0xFF
            val len = (bytes[offset + 1].toInt() and 0xFF) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8)
            offset += 3
            if (offset + len > bytes.size) {
                return null
            }
            values[attrId] = if (len > 0) String(bytes, offset, len, Charsets.UTF_8) else ""
            offset += len
            parsedCount++
        }

        return ParsedAncsAttributes(
            uid = uid,
            appId = values[ATTR_APP_ID].orEmpty(),
            title = values[ATTR_TITLE].orEmpty(),
            subtitle = values[ATTR_SUBTITLE].orEmpty(),
            message = values[ATTR_MESSAGE].orEmpty(),
            date = values[ATTR_DATE].orEmpty(),
            positiveLabel = values[ATTR_POSITIVE_LABEL].orEmpty(),
            negativeLabel = values[ATTR_NEGATIVE_LABEL].orEmpty()
        )
    }

    companion object {
        const val CMD_GET_NOTIFICATION_ATTRIBUTES = 0x00
        const val CMD_PERFORM_NOTIFICATION_ACTION = 0x02

        const val ATTR_APP_ID = 0
        const val ATTR_TITLE = 1
        const val ATTR_SUBTITLE = 2
        const val ATTR_MESSAGE = 3
        const val ATTR_DATE = 5
        const val ATTR_POSITIVE_LABEL = 6
        const val ATTR_NEGATIVE_LABEL = 7

        const val ACTION_POSITIVE = 0
        const val ACTION_NEGATIVE = 1

        private const val MAX_TITLE_LEN = 96
        private const val MAX_SUBTITLE_LEN = 64
        private const val MAX_MESSAGE_LEN = 512
        private const val MAX_RESPONSE_BYTES = 4096
    }
}
