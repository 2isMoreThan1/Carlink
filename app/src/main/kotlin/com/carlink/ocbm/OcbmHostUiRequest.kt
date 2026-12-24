package com.carlink.ocbm

/** Reads the string fields of Apple's bplist00 requestUI command without walking arbitrary objects. */
internal object OcbmHostUiRequest {
    fun matches(bytes: ByteArray): Boolean {
        if (bytes.size !in 40..4096) return false
        return runCatching {
            val plist = Reader(bytes)
            if (plist.string(plist.lookup(plist.root, "type")) != "requestUI") return false
            val params = plist.lookup(plist.root, "params")
            plist.string(plist.lookup(params, "url")) != "videoplayback:"
        }.getOrDefault(false)
    }

    private class Reader(private val bytes: ByteArray) {
        private val trailer = bytes.size - 32
        private val offsetWidth = bytes[trailer + 6].toInt() and 255
        private val referenceWidth = bytes[trailer + 7].toInt() and 255
        private val count = number(trailer + 8, 8, bytes.size)
        private val table = number(trailer + 24, 8, bytes.size)
        val root = number(trailer + 16, 8, bytes.size)

        init {
            require(String(bytes, 0, 8, Charsets.US_ASCII) == "bplist00")
            require(offsetWidth in 1..8 && referenceWidth in 1..8 && root < count)
            require(table in 8..trailer && count <= (trailer - table) / offsetWidth)
        }

        fun lookup(ref: Int?, key: String): Int? {
            if (ref == null) return null
            val at = offset(ref)
            if (marker(at) ushr 4 != 0xD) return null
            val (size, entries) = layout(at)
            val maxEntries = (table - entries) / (2 * referenceWidth)
            require(size <= maxEntries)
            val values = entries + size * referenceWidth
            for (i in 0 until size) {
                val keyRef = number(entries + i * referenceWidth, referenceWidth, table)
                if (string(keyRef) == key) return number(values + i * referenceWidth, referenceWidth, table)
            }
            return null
        }

        fun string(ref: Int?): String? {
            if (ref == null) return null
            val at = offset(ref)
            val kind = marker(at) ushr 4
            if (kind != 5 && kind != 6) return null
            val (size, start) = layout(at)
            val width = if (kind == 5) 1 else 2
            require(size <= (table - start) / width)
            return String(bytes, start, size * width, if (kind == 5) Charsets.US_ASCII else Charsets.UTF_16BE)
        }

        private fun offset(ref: Int): Int {
            require(ref in 0 until count)
            return number(table + ref * offsetWidth, offsetWidth, trailer).also { require(it in 8 until table) }
        }

        private fun layout(at: Int): Pair<Int, Int> {
            val size = marker(at) and 15
            if (size < 15) return size to at + 1
            val lengthMarker = marker(at + 1)
            require(lengthMarker in 0x10..0x13)
            val width = 1 shl (lengthMarker and 15)
            return number(at + 2, width, table) to at + 2 + width
        }

        private fun marker(at: Int): Int {
            require(at in 8 until table)
            return bytes[at].toInt() and 255
        }

        private fun number(at: Int, width: Int, limit: Int): Int {
            require(width in 1..8 && at >= 0 && at <= limit - width)
            var result = 0L
            for (i in at until at + width) {
                result = (result shl 8) or (bytes[i].toLong() and 255L)
                require(result <= Int.MAX_VALUE)
            }
            return result.toInt()
        }
    }
}
