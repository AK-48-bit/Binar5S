package com.example.binar5s.protocol

/**
 * The heater's own operating stage.
 *
 * The device reports two raw bytes, `stage` (R10) and `mode` (R11), which are **not** meaningful
 * on their own — they have to be combined. The combination below is the one the vendor
 * application uses (`Control.calcStageBinar5S`), recovered from its APK, and it is confirmed by a
 * recorded start-up cycle: `(2,3) → (2,6) → (3,2) → (4,0) → (0,1)` comes out as
 * ignition → chamber heating → running → completion → ready, which is exactly the physical order.
 *
 * `power` is a separate output: while running, the vendor app shows "Малый" / "Средний" /
 * "Максимальный" depending on it.
 */
data class HeaterStage(
    /** The stage number the vendor application derives, 1..14. */
    val number: Int,
    val kind: StageKind,
    /** 0 when not applicable, otherwise 1..3. */
    val power: Int,
) {
    companion object {

        /** The vendor application shows this combination as "ready" regardless of the table. */
        private const val READY_STAGE = 0
        private const val READY_MODE = 1

        /** Stage number reported for the ready state; it is outside the 1..14 table. */
        const val READY_NUMBER = 0

        fun of(stage: Int, mode: Int): HeaterStage {
            if (stage == READY_STAGE && mode == READY_MODE) {
                return HeaterStage(READY_NUMBER, StageKind.READY, 0)
            }
            val (number, power) = derive(stage, mode)
            return HeaterStage(number, kindOf(number), power)
        }

        /** `Control.calcStageBinar5S(stage, mode)` — returns the stage number and the power. */
        private fun derive(stage: Int, mode: Int): Pair<Int, Int> = when (stage) {
            0 -> when (mode) {
                2 -> 12 to 0
                4 -> 6 to 0
                else -> 1 to 0
            }

            1 -> when (mode) {
                0 -> 11 to 0
                1 -> 7 to 0
                else -> 1 to 0
            }

            // The vendor expression reduces to "mode 6 means chamber heating, anything else means
            // ignition"; the decompiled form renders it as a tautology but the behaviour is this.
            2 -> if (mode == 6) 14 to 0 else 13 to 0

            3 -> when (mode) {
                0 -> 3 to 1
                2 -> 3 to 3
                4, 6 -> 12 to 0
                5 -> 11 to 0
                7 -> 10 to 0
                8 -> 3 to 2
                // Modes 1, 3 and 9+ keep the previous power in the vendor app; reported as 0 here.
                else -> 3 to 0
            }

            4 -> 4 to 0

            else -> 1 to 0
        }

        private fun kindOf(number: Int): StageKind = when (number) {
            2, 3 -> StageKind.RUNNING
            4 -> StageKind.COMPLETION
            5, 10 -> StageKind.PUMP
            6 -> StageKind.REFILL
            7 -> StageKind.BLOCKED
            8 -> StageKind.STOPPED
            9 -> StageKind.ECO
            11 -> StageKind.WAITING
            12 -> StageKind.BLOWING
            13 -> StageKind.IGNITION
            14 -> StageKind.HEATING
            else -> StageKind.UNKNOWN
        }
    }
}

/**
 * What the stage means, decoupled from the wording shown to the user.
 *
 * Names come from `Control.setStage` in the vendor application; the UI maps each kind to a string
 * and a colour.
 */
enum class StageKind {
    /** Stage 1: the combination is not recognised. */
    UNKNOWN,

    /** Stages 2 and 3: the burner is running. `power` selects the wording. */
    RUNNING,

    /** Stage 4: shutdown. */
    COMPLETION,

    /** Stages 5 and 10: circulation pump. */
    PUMP,

    /** Stage 6: priming. */
    REFILL,

    /** Stage 7: the heater is blocked. */
    BLOCKED,

    /** Stage 8: stopped. */
    STOPPED,

    /** Stage 9: economy mode. */
    ECO,

    /** Stage 11: standby. */
    WAITING,

    /** Stage 12: blow-out. */
    BLOWING,

    /** Stage 13: ignition. */
    IGNITION,

    /** Stage 14: chamber heating. */
    HEATING,

    /** `stage == 0 && mode == 1`: ready, no work in progress. */
    READY,
}
