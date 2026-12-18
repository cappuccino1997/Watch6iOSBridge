package com.nlstudio.watch6bridge.ble

import com.nlstudio.watch6bridge.model.MediaTrackState

object AmsMediaController {
    // Entity IDs
    private const val ENTITY_PLAYER: Byte = 0x00
    private const val ENTITY_QUEUE: Byte = 0x01
    private const val ENTITY_TRACK: Byte = 0x02

    // Remote Command IDs (Apple Media Service Spec)
    const val CMD_PLAY: Byte = 0x00
    const val CMD_PAUSE: Byte = 0x01
    const val CMD_TOGGLE_PLAY_PAUSE: Byte = 0x02
    const val CMD_NEXT_TRACK: Byte = 0x03
    const val CMD_PREVIOUS_TRACK: Byte = 0x04
    const val CMD_VOLUME_UP: Byte = 0x05
    const val CMD_VOLUME_DOWN: Byte = 0x06

    // Subscription payloads for Entity Update characteristic
    fun buildPlayerSubscription(): ByteArray = byteArrayOf(
        ENTITY_PLAYER,
        0x00, // PlayerAttributeIDName
        0x01, // PlayerAttributeIDPlaybackInfo
        0x02  // PlayerAttributeIDVolume
    )

    fun buildTrackSubscription(): ByteArray = byteArrayOf(
        ENTITY_TRACK,
        0x00, // TrackAttributeIDArtist
        0x01, // TrackAttributeIDAlbum
        0x02  // TrackAttributeIDTitle
    )

    fun applyEntityUpdate(current: MediaTrackState, packet: ByteArray): MediaTrackState {
        if (packet.size < 3) return current
        val entityId = packet[0]
        val attrId = packet[1].toInt() and 0xFF
        // packet[2] is EntityUpdateFlags (truncated, etc.)
        val value = if (packet.size > 3) String(packet, 3, packet.size - 3, Charsets.UTF_8) else ""

        return when (entityId) {
            ENTITY_PLAYER -> when (attrId) {
                0 -> current.copy(playerName = value)
                1 -> {
                    // Format: "PlaybackState,PlaybackRate,ElapsedTime" where state "1" = Playing
                    val stateCode = value.substringBefore(',').trim()
                    current.copy(isPlaying = stateCode == "1")
                }
                2 -> {
                    val vol = value.toFloatOrNull() ?: current.volume
                    current.copy(volume = vol.coerceIn(0f, 1f))
                }
                else -> current
            }
            ENTITY_TRACK -> when (attrId) {
                0 -> current.copy(artist = value)
                1 -> current.copy(album = value)
                2 -> current.copy(title = value.ifBlank { "Đang phát trên iPhone" })
                else -> current
            }
            else -> current
        }
    }
}
