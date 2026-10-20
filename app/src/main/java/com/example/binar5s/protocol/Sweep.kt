package com.example.binar5s.protocol

/**
 * Accumulates the outcome of a read-only parameter sweep.
 *
 * The device answers a read request in three distinguishable ways, and the difference matters
 * when mapping out an unknown layout:
 *
 *  * **with a value** — the parameter exists and currently has data;
 *  * **echoed but flagged empty / wait** — the parameter exists but has nothing to report;
 *  * **not echoed at all** — the slot comes back blank, meaning the number is unknown to the
 *    device. Parameter 8 and 9 behave this way because they are the write-only siblings of 3
 *    and 4, which the pairing write uses.
 *
 * A number that ever reported a value is remembered as such; a later empty answer cannot demote
 * it, because the poll cycle re-reads the same numbers continuously.
 */
class SweepResult {

    private val withValues = sortedMapOf<Int, Long>()
    private val echoedEmpty = sortedSetOf<Int>()

    val valuesWithData: Map<Int, Long> get() = sortedMapOf<Int, Long>().apply { putAll(withValues) }

    val echoedWithoutData: Set<Int> get() = echoedEmpty.toSortedSet()

    /**
     * Records the slots of [typeParam] only, so an `F` slot can never be counted as an `R` one
     * (their number spaces overlap completely).
     */
    fun record(typeParam: Int, slots: List<SlotValue>) {
        // Only the two parameter spaces the sweep maps; a command slot with a value must never end
        // up in the results.
        if (typeParam != ParamType.F && typeParam != ParamType.R) return

        slots.forEach { slot ->
            if (slot.typeParam != typeParam) return@forEach
            if (slot.isUsable) {
                withValues[slot.numParam] = slot.value
                echoedEmpty.remove(slot.numParam)
            } else if (!withValues.containsKey(slot.numParam)) {
                echoedEmpty.add(slot.numParam)
            }
        }
    }

    /** Numbers in [range] the device never echoed at all: unknown to the device, or write-only. */
    fun notEchoed(range: IntRange): List<Int> =
        range.filterNot { withValues.containsKey(it) || echoedEmpty.contains(it) }

    val isEmpty: Boolean get() = withValues.isEmpty() && echoedEmpty.isEmpty()
}
