package com.nlstudio.watch6bridge

import com.nlstudio.watch6bridge.ble.AncsNotificationEvent
import com.nlstudio.watch6bridge.ble.AncsPacketAssembler
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AncsPacketAssemblerTest {

    @Test
    fun parseNotificationSource_parsesIncomingCallAndFlags() {
        val packet = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(AncsNotificationEvent.EVENT_ADDED.toByte())
            .put((AncsNotificationEvent.FLAG_POSITIVE_ACTION or AncsNotificationEvent.FLAG_NEGATIVE_ACTION).toByte())
            .put(AncsNotificationEvent.CATEGORY_INCOMING_CALL.toByte())
            .put(1.toByte())
            .putInt(4242)
            .array()

        val assembler = AncsPacketAssembler()
        val parsed = assembler.parseNotificationSource(packet)

        assertNotNull(parsed)
        assertTrue(parsed!!.isAdded)
        assertFalse(parsed.isPreExisting)
        assertTrue(parsed.hasPositiveAction)
        assertTrue(parsed.hasNegativeAction)
        assertEquals(AncsNotificationEvent.CATEGORY_INCOMING_CALL, parsed.categoryId)
        assertEquals(4242, parsed.uid)
    }

    @Test
    fun onDataSourceChunk_reassemblesFragmentedVietnameseUtf8Message() {
        val assembler = AncsPacketAssembler()
        val uid = 99
        assembler.buildGetAttributesCommand(
            uid = uid,
            includePositiveLabel = true,
            includeNegativeLabel = true
        )

        val fullResponse = buildAncsResponse(
            uid = uid,
            attrs = listOf(
                AncsPacketAssembler.ATTR_APP_ID to "com.vng.zalo",
                AncsPacketAssembler.ATTR_TITLE to "Nguyễn Văn Ánh",
                AncsPacketAssembler.ATTR_SUBTITLE to "Zalo",
                AncsPacketAssembler.ATTR_MESSAGE to "Xin chào! Bạn vừa nhận được +5.000.000đ từ tài khoản Techcombank.",
                AncsPacketAssembler.ATTR_DATE to "20261218T220500",
                AncsPacketAssembler.ATTR_POSITIVE_LABEL to "Mở",
                AncsPacketAssembler.ATTR_NEGATIVE_LABEL to "Xóa"
            )
        )

        // Split into 20-byte BLE MTU chunks (intentionally cuts multi-byte UTF-8 chars across chunk boundaries!)
        var result: com.nlstudio.watch6bridge.ble.ParsedAncsAttributes? = null
        var idx = 0
        while (idx < fullResponse.size) {
            val end = minOf(idx + 20, fullResponse.size)
            val chunk = fullResponse.copyOfRange(idx, end)
            val parsed = assembler.onDataSourceChunk(chunk)
            if (end < fullResponse.size) {
                assertNull("Should not emit before all attributes arrive", parsed)
            } else {
                result = parsed
            }
            idx = end
        }

        assertNotNull(result)
        assertEquals("com.vng.zalo", result!!.appId)
        assertEquals("Nguyễn Văn Ánh", result.title)
        assertEquals("Xin chào! Bạn vừa nhận được +5.000.000đ từ tài khoản Techcombank.", result.message)
        assertEquals("Mở", result.positiveLabel)
        assertEquals("Xóa", result.negativeLabel)
    }

    @Test
    fun buildPerformActionCommand_encodesUidAndAction() {
        val assembler = AncsPacketAssembler()
        val decline = assembler.buildPerformActionCommand(uid = 12345, positive = false)
        assertEquals(6, decline.size)
        assertEquals(0x02.toByte(), decline[0])
        val uid = ByteBuffer.wrap(decline, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(12345, uid)
        assertEquals(0x01.toByte(), decline[5])
    }

    @Test
    fun buildGetAttributesCommand_omitsMaxLengthForPositiveAndNegativeLabels() {
        val assembler = AncsPacketAssembler()
        val cmd = assembler.buildGetAttributesCommand(
            uid = 0x01020304,
            includePositiveLabel = true,
            includeNegativeLabel = true
        )

        // Expected exact Apple ANCS spec bytes:
        // [0]    = 0x00 (CMD_GET_NOTIFICATION_ATTRIBUTES)
        // [1..4] = 0x04, 0x03, 0x02, 0x01 (UID little-endian)
        // [5]    = 0x00 (ATTR_APP_ID, NO length bytes)
        // [6..8] = 0x01, 0x60, 0x00 (ATTR_TITLE, maxLen=96 LE)
        // [9..11]= 0x02, 0x40, 0x00 (ATTR_SUBTITLE, maxLen=64 LE)
        // [12..14]=0x03, 0x00, 0x02 (ATTR_MESSAGE, maxLen=512 LE)
        // [15]   = 0x05 (ATTR_DATE, NO length bytes)
        // [16]   = 0x06 (ATTR_POSITIVE_LABEL, NO length bytes!)
        // [17]   = 0x07 (ATTR_NEGATIVE_LABEL, NO length bytes!)
        val expected = byteArrayOf(
            0x00,
            0x04, 0x03, 0x02, 0x01,
            0x00,
            0x01, 0x60, 0x00,
            0x02, 0x40, 0x00,
            0x03, 0x00, 0x02,
            0x05,
            0x06,
            0x07
        )
        assertArrayEquals(expected, cmd)
    }

    @Test
    fun onDataSourceChunk_recoversWhenPreviousUidStalled() {
        val assembler = AncsPacketAssembler()
        assembler.buildGetAttributesCommand(uid = 10, includePositiveLabel = false, includeNegativeLabel = false)
        assembler.buildGetAttributesCommand(uid = 20, includePositiveLabel = false, includeNegativeLabel = false)

        // Send only a partial/truncated chunk for UID 10
        val partial10 = byteArrayOf(0x00, 10, 0, 0, 0, 0x00, 0x05, 0x00, 'c'.code.toByte())
        assertNull(assembler.onDataSourceChunk(partial10))

        // Now a complete response arrives for UID 20; assembler must drop stalled UID 10 and deliver UID 20
        val full20 = buildAncsResponse(
            uid = 20,
            attrs = listOf(
                AncsPacketAssembler.ATTR_APP_ID to "com.apple.MobileSMS",
                AncsPacketAssembler.ATTR_TITLE to "Test",
                AncsPacketAssembler.ATTR_SUBTITLE to "",
                AncsPacketAssembler.ATTR_MESSAGE to "Alo",
                AncsPacketAssembler.ATTR_DATE to "20261219T080500"
            )
        )
        val parsed = assembler.onDataSourceChunk(full20)
        assertNotNull(parsed)
        assertEquals(20, parsed!!.uid)
        assertEquals("Alo", parsed.message)
    }

    private fun buildAncsResponse(uid: Int, attrs: List<Pair<Int, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(AncsPacketAssembler.CMD_GET_NOTIFICATION_ATTRIBUTES)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(uid).array())
        for ((attrId, value) in attrs) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out.write(attrId)
            out.write(bytes.size and 0xFF)
            out.write((bytes.size shr 8) and 0xFF)
            out.write(bytes)
        }
        return out.toByteArray()
    }
}
