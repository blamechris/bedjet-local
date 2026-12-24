package com.blamechris.bedjetlocal.protocol

/**
 * What the wire said, not what the device means. Every field is nullable: a truncated or
 * unexpected packet decodes as far as it can and reports the rest in [anomalies].
 */
class StatusPacket(
    val raw: ByteArray,
    val packetFormat: Int? = null,
    val packetType: Int? = null,
    val declaredLength: Int? = null,
    val timeRemainingS: Int? = null,
    val actualTempC: Double? = null,
    val targetTempC: Double? = null,
    val ambientTempC: Double? = null,
    val mode: StatusMode? = null,
    val modeRaw: Int? = null,
    val fanStep: Int? = null,
    val fanPercent: Int? = null,
    val minTempC: Double? = null,
    val maxTempC: Double? = null,
    val maxRuntimeS: Int? = null,
    val turboElapsedS: Int? = null,
    val checksumOk: Boolean? = null,
    val anomalies: List<String> = emptyList(),
) {
    /** Full packet size the header declares, header included. */
    val expectedTotal: Int? get() = declaredLength?.let { it + HEADER_LENGTH }

    /** The length byte decides this, not the partial flag (which stays set after reassembly). */
    val isComplete: Boolean get() = expectedTotal?.let { raw.size >= it } ?: false

    /**
     * Whether this packet's fields may be believed. **Anything that acts on device state must
     * gate on this** (RL-017: a tail fragment once decoded as "standby" and was accepted as
     * proof that a heater had switched off). The checksum covers only the bytes the header
     * declares, so the declared length must also reach every field device state is built
     * from ([MIN_TRUSTED_LENGTH], #57).
     */
    val isTrustworthy: Boolean
        get() = checksumOk == true && isComplete && (expectedTotal ?: 0) >= MIN_TRUSTED_LENGTH
}
