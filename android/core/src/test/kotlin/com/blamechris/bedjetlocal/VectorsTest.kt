package com.blamechris.bedjetlocal

import com.blamechris.bedjetlocal.device.BedJetState
import com.blamechris.bedjetlocal.protocol.CommandEncodingException
import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.protocol.Decode
import com.blamechris.bedjetlocal.protocol.Encode
import com.blamechris.bedjetlocal.protocol.computeChecksum
import com.blamechris.bedjetlocal.protocol.toHex
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The Kotlin protocol layer against the vectors generated from the Python one, which include
 * the seven packets captured from the real unit. If these disagree, Kotlin is wrong.
 */
class VectorsTest {
    private val vectors = loadVectors()

    private fun JSONObject.nullable(key: String): Any? = if (isNull(key)) null else get(key)

    private fun number(value: Any?): Double? = (value as Number?)?.toDouble()

    @Test
    fun `schema is the one this test understands`() {
        assertEquals(1, vectors.getInt("schema"))
    }

    @Test
    fun `decode agrees with Python on every vector`() {
        val cases = vectors.getJSONArray("decode")
        assertTrue(cases.length() >= 15)
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val name = case.getString("name")
            val data = hex(case.getString("hex"))
            val want = case.getJSONObject("expected")
            val packet = Decode.decodeStatus(data)
            val state = BedJetState.fromStatus(packet)

            assertEquals(name, want.getBoolean("looks_like_packet_start"), Decode.looksLikePacketStart(data))
            assertEquals(name, want.getBoolean("is_complete"), packet.isComplete)
            assertEquals(name, want.nullable("checksum_ok"), packet.checksumOk)
            assertEquals(name, want.getBoolean("is_trustworthy"), packet.isTrustworthy)
            assertEquals(name, want.nullable("packet_format"), packet.packetFormat)
            assertEquals(name, want.nullable("packet_type"), packet.packetType)
            assertEquals(name, want.nullable("declared_length"), packet.declaredLength)
            assertEquals(name, want.nullable("time_remaining_s"), packet.timeRemainingS)
            assertEquals(name, number(want.nullable("actual_temp_c")), packet.actualTempC)
            assertEquals(name, number(want.nullable("target_temp_c")), packet.targetTempC)
            assertEquals(name, number(want.nullable("ambient_temp_c")), packet.ambientTempC)
            assertEquals(name, number(want.nullable("min_temp_c")), packet.minTempC)
            assertEquals(name, number(want.nullable("max_temp_c")), packet.maxTempC)
            assertEquals(name, want.nullable("mode"), packet.mode?.name?.lowercase())
            assertEquals(name, want.nullable("mode_raw"), packet.modeRaw)
            assertEquals(name, want.nullable("fan_step"), packet.fanStep)
            assertEquals(name, want.nullable("fan_percent"), packet.fanPercent)
            assertEquals(name, want.nullable("max_runtime_s"), packet.maxRuntimeS)
            assertEquals(name, want.nullable("turbo_elapsed_s"), packet.turboElapsedS)
            assertEquals(name, want.getInt("anomaly_count"), packet.anomalies.size)
            assertEquals(name, want.getString("power"), state.power.name.lowercase())
            assertEquals(name, want.getBoolean("fan_is_stale"), state.fanIsStale)
        }
    }

    private fun encode(op: String, args: JSONObject): ByteArray = when (op) {
        "turn_off" -> Encode.turnOff()
        "set_mode" -> Encode.setMode(CommandMode.valueOf(args.getString("mode").uppercase()))
        "set_fan_percent" -> Encode.setFanPercent(args.getInt("percent"))
        "set_fan_step" -> Encode.setFanStep(args.getInt("step"))
        "set_temperature" -> Encode.setTemperature(
            args.getDouble("celsius"),
            number(args.nullable("min_c")),
            number(args.nullable("max_c")),
        )
        "set_timer" -> Encode.setTimer(
            args.getInt("hours"),
            args.getInt("minutes"),
            args.getInt("max_runtime_s"),
        )
        else -> error("unknown encode op $op")
    }

    @Test
    fun `encode agrees with Python on every vector, refusals included`() {
        val cases = vectors.getJSONArray("encode")
        assertTrue(cases.length() >= 40)
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val name = case.getString("name")
            val result = try {
                encode(case.getString("op"), case.getJSONObject("args")).toHex("")
            } catch (e: CommandEncodingException) {
                null
            }
            if (case.optBoolean("error", false)) {
                if (result != null) fail("$name: Python refuses this, Kotlin encoded $result")
            } else {
                assertEquals(name, case.getString("hex"), result)
            }
        }
    }

    @Test
    fun `snapping agrees with Python, including round-half-even ties`() {
        val cases = vectors.getJSONArray("snap")
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val op = case.getString("op")
            val name = "$op(${case.get("in")})"
            val result: Double? = try {
                when (op) {
                    "snap_fan_percent" -> Encode.snapFanPercent(case.getInt("in")).toDouble()
                    "snap_target_c" -> Encode.snapTargetC(case.getDouble("in"))
                    else -> error("unknown snap op $op")
                }
            } catch (e: CommandEncodingException) {
                null
            }
            if (case.optBoolean("error", false)) {
                if (result != null) fail("$name: Python refuses this, Kotlin gave $result")
            } else {
                assertEquals(name, case.getDouble("out"), result)
            }
        }
    }

    @Test
    fun `checksum agrees with Python`() {
        val cases = vectors.getJSONArray("checksum")
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            assertEquals(case.getInt("checksum"), computeChecksum(hex(case.getString("body_hex"))))
        }
    }
}
