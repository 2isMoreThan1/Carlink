package com.carlink.navigation

import org.json.JSONArray

/** The driver's direction through one lane, expressed in Apple's signed degrees. */
data class LaneHint(
    val angle: Int,
    val recommended: Boolean,
    val otherAngles: List<Int>,
)

internal data class LaneRecord(
    val index: Int,
    val status: Int,
    val angles: List<Int>,
    val highlight: Int?,
) {
    val isValid: Boolean
        get() = index in 0 until MAX_LANES && status in 0..2 && angles.size in 1..MAX_LANES &&
            angles.all { it in -180..180 } && (highlight == null || highlight in -180..180)

    companion object {
        const val MAX_LANES = 16
    }
}

internal data class LaneBlock(val index: Int, val lanes: List<LaneRecord>)

/** A route-scoped cache. Only a complete block explicitly selected by the phone is displayed. */
internal class LaneGuidanceFeed {
    private data class Block(val size: Int, val records: MutableMap<Int, LaneRecord>)

    private val blocks = LinkedHashMap<Int, Block>()
    private var activeBlock: Int? = null
    private var presenting: Boolean? = null

    fun clear() {
        blocks.clear()
        activeBlock = null
        presenting = null
    }

    fun onGuidance(index: Int?, showing: Boolean?, maneuverChanged: Boolean) {
        if (maneuverChanged) {
            activeBlock = null
            presenting = false
        }
        if (index != null) activeBlock = index
        if (showing != null) presenting = showing
    }

    fun accept(block: LaneBlock) {
        val size = block.lanes.size
        if (block.index !in 0..0xffff || size !in 1..LaneRecord.MAX_LANES ||
            block.lanes.any { !it.isValid || it.index >= size }
        ) return
        val records = block.lanes.associateBy { it.index }
        if (records.size != size) return
        save(block.index, Block(size, records.toMutableMap()))
    }

    /** Enigy's decoded 0x5204 records. */
    fun accept(payload: Map<String, Any>) {
        val blockIndex = payload.int("guidanceIndex")?.takeIf { it in 0..0xffff } ?: return
        val index = payload.int("index")?.takeIf { it in 0 until LaneRecord.MAX_LANES } ?: return
        // An index can be reused on a reroute. Never keep its old lanes during a replacement.
        if (index == 0) blocks.remove(blockIndex)
        // A count lets us distinguish a complete block from a partial or lost burst.
        val count = payload.int("laneCount")?.takeIf { it in 1..LaneRecord.MAX_LANES } ?: return
        if (index >= count) return
        val status = payload.int("laneStatus") ?: return
        val angles =
            (payload["laneAngles"] as? JSONArray)?.let { array ->
                if (array.length() > LaneRecord.MAX_LANES) return
                List(array.length()) { position -> array.opt(position).wireInt() ?: return }
            }?.takeIf { it.isNotEmpty() } ?: listOfNotNull(payload.int("laneAngle"))
        val highlight = payload.int("laneAngleHighlight")
        val record = LaneRecord(index, status, angles.ifEmpty { listOfNotNull(highlight) }, highlight)
        if (!record.isValid) return

        if (index == 0) {
            save(blockIndex, Block(count, mutableMapOf(0 to record)))
            return
        }
        val block = blocks[blockIndex]?.takeIf { it.size == count && it.records.size < count } ?: return
        block.records[index] = record
    }

    fun visibleLanes(linkedBlock: Int? = null): List<LaneHint> {
        if (presenting == false) return emptyList()
        val index = activeBlock.takeIf { presenting == true } ?: linkedBlock
        val block = index?.let(blocks::get) ?: return emptyList()
        if (block.records.size != block.size) return emptyList()
        val preferred = block.records.values.any { it.status == 2 }
        val targetStatus = if (preferred) 2 else 1
        if (block.records.values.none { it.status == targetStatus }) return emptyList()

        return List(block.size) { index ->
            val lane = block.records.getValue(index)
            val recommended = lane.status == targetStatus
            val angle = if (recommended) lane.highlight ?: lane.angles.first() else lane.angles.first()
            val others = if (recommended) emptyList() else lane.angles.distinct().filter { it != angle }
            LaneHint(angle, recommended, others)
        }
    }

    fun status(linkedBlock: Int? = null): String {
        val lanes = visibleLanes(linkedBlock)
        return when {
            lanes.isNotEmpty() -> "${lanes.size} lanes, ${lanes.count { it.recommended }} recommended"
            presenting == true -> "Waiting for the iPhone's current lane block"
            blocks.isNotEmpty() -> "Lane data received. Waiting for the iPhone to show lanes"
            else -> "No lane blocks received from the adapter"
        }
    }

    private fun save(index: Int, block: Block) {
        blocks.remove(index)
        blocks[index] = block
        if (blocks.size > MAX_BLOCKS) blocks.remove(blocks.keys.first())
    }

    private fun Map<String, Any>.int(key: String): Int? = get(key).wireInt()

    private fun Any?.wireInt(): Int? {
        val number = this as? Number ?: return null
        return number.toInt().takeIf { it.toDouble() == number.toDouble() }
    }

    private companion object {
        const val MAX_BLOCKS = 512
    }
}
