package com.blamechris.bedjetlocal

import org.json.JSONObject
import java.io.File

fun hex(text: String): ByteArray {
    val clean = text.replace(" ", "")
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** Captured from the real unit: tests/fixtures/PROVENANCE.md. */
object Fixtures {
    val COOL = hex("01561b01093b192d3004090c0026340000290012019a0110ff001534000031")
    val OFF_STANDBY = hex("01561b01000000303000090000145000002c0012019a0110ff00153400008e")

    /** RL-017: bytes 20-30 of a real packet, once accepted as proof a heater was off. */
    val CORRUPT_TAIL = hex("019a0110ff001534000022")
}

/** `tests/vectors/protocol-vectors.json`, generated from the Python protocol layer. */
fun loadVectors(): JSONObject {
    val path = System.getProperty("bedjet.vectors")
        ?: error("the bedjet.vectors system property is not set (see core/build.gradle.kts)")
    val file = File(path)
    check(file.exists()) { "shared vectors not found at $path" }
    return JSONObject(file.readText())
}
