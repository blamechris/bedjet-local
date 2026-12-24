package com.blamechris.bedjetlocal.device

import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.protocol.StatusPacket

/** Whether the unit is running. UNKNOWN is a real state, not a bug: never collapse it to OFF. */
enum class Power { ON, OFF, UNKNOWN }

/**
 * What the layers above the protocol may know about the bed, built from one trustworthy
 * status packet. It says nothing about the link: link and power are independent and neither
 * may be inferred from the other.
 */
data class BedJetState(
    val power: Power,
    val mode: StatusMode?,
    val targetTempC: Double?,
    val actualTempC: Double?,
    val ambientTempC: Double?,
    val fanPercent: Int?,
    val timeRemainingS: Int?,
    /** Bounds for the mode the device is in *now*; they move with the mode (RL-013). */
    val minTargetC: Double?,
    val maxTargetC: Double?,
    val maxRuntimeS: Int?,
    val anomalies: List<String>,
) {
    /** The fan byte keeps its last-set value in standby (RL-013): a memory, not airflow. */
    val fanIsStale: Boolean get() = power == Power.OFF && fanPercent != null

    companion object {
        fun fromStatus(packet: StatusPacket): BedJetState {
            val power = when (packet.mode) {
                StatusMode.STANDBY -> Power.OFF
                StatusMode.COOL, StatusMode.HEAT, StatusMode.TURBO, StatusMode.DRY -> Power.ON
                null -> Power.UNKNOWN
            }
            return BedJetState(
                power = power,
                mode = packet.mode,
                targetTempC = packet.targetTempC,
                actualTempC = packet.actualTempC,
                ambientTempC = packet.ambientTempC,
                fanPercent = packet.fanPercent,
                timeRemainingS = packet.timeRemainingS,
                minTargetC = packet.minTempC,
                maxTargetC = packet.maxTempC,
                maxRuntimeS = packet.maxRuntimeS,
                anomalies = packet.anomalies,
            )
        }
    }
}
