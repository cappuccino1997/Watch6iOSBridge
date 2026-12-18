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
