package com.carlink.navigation

/** Reads a complete 0x5204 frame from the adapter's raw iAP2 forwarding field. */
internal object Iap2LaneParser {
    private const val MAX_HEX_LENGTH = 8192
    private const val HEADER_SIZE = 6

    fun isLaneFrame(hex: String): Boolean = hex.startsWith("4040") && hex.startsWith("5204", startIndex = 8)

    fun parse(hex: String): LaneBlock? {
        if (!isLaneFrame(hex) || hex.length !in HEADER_SIZE * 2..MAX_HEX_LENGTH || hex.length % 2 != 0) return null
        val bytes = ByteArray(hex.length / 2)
        for (i in bytes.indices) {
            val hi = hex[2 * i].digitToIntOrNull(16) ?: return null
            val lo = hex[2 * i + 1].digitToIntOrNull(16) ?: return null
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        val length = bytes.u16(2)
        if (length !in HEADER_SIZE..bytes.size || bytes.size - length > 1) return null
        if (length != bytes.size && bytes[length] != 0.toByte()) return null

        var blockIndex: Int? = null
        val lanes = mutableListOf<LaneRecord>()
        if (!visitFields(bytes, HEADER_SIZE, length) { id, offset, size ->
                when (id) {
                    1 -> blockIndex = bytes.unsignedIndex(offset, size) ?: return null
                    2 -> {
                        if (lanes.size == LaneRecord.MAX_LANES) return null
                        lanes += parseLane(bytes, offset, offset + size) ?: return null
                    }
                }
            }
        ) return null
        return LaneBlock(blockIndex ?: return null, lanes.takeIf { it.isNotEmpty() } ?: return null)
    }

    private fun parseLane(bytes: ByteArray, start: Int, end: Int): LaneRecord? {
        var index: Int? = null
        var status: Int? = null
        var highlight: Int? = null
        val angles = mutableListOf<Int>()
        if (!visitFields(bytes, start, end) { id, offset, size ->
                when (id) {
                    0 -> index = bytes.unsignedIndex(offset, size) ?: return null
                    1 -> {
                        if (size != 1) return null
                        status = bytes.u8(offset)
                    }
                    2 -> {
                        // iOS sends direction values in repeated fields or packed into one field.
                        if (size < 2 || size % 2 != 0 || angles.size + size / 2 > LaneRecord.MAX_LANES) return null
                        for (position in offset until offset + size step 2) {
                            angles += bytes.u16(position).toShort().toInt()
                        }
                    }
                    3 -> {
                        if (size != 2) return null
                        highlight = bytes.u16(offset).toShort().toInt()
                    }
                }
            }
        ) return null
        // Apple can provide just a highlight for a lane.
        if (angles.isEmpty()) highlight?.let(angles::add)
        return LaneRecord(index ?: return null, status ?: return null, angles, highlight).takeIf { it.isValid }
    }

    private inline fun visitFields(bytes: ByteArray, start: Int, end: Int, visit: (Int, Int, Int) -> Unit): Boolean {
        var position = start
        while (position < end) {
            if (end - position < 4) return false
            val length = bytes.u16(position)
            if (length !in 4..(end - position)) return false
            visit(bytes.u16(position + 2), position + 4, length - 4)
            position += length
        }
        return true
    }

    private fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xff

    private fun ByteArray.u16(offset: Int): Int = (u8(offset) shl 8) or u8(offset + 1)

    private fun ByteArray.unsignedIndex(offset: Int, size: Int): Int? =
        when (size) {
            1 -> u8(offset)
            2 -> u16(offset)
            else -> null
        }
}
