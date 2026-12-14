package com.olaha.service

import android.content.Context
import org.json.JSONObject

data class DecodedFrame(val id: Int, val rawId: Int, val signals: Map<String, Double>)

private data class SignalSpec(
    val name: String,
    val start: Int,
    val length: Int,
    val intel: Boolean,
    val scale: Double,
    val offset: Double,
    val signed: Boolean
)

class CanDecoder(context: Context) {
    private val messages = HashMap<Int, List<SignalSpec>>()

    init {
        val root = JSONObject(
            context.assets.open("can_database.json").bufferedReader().use { it.readText() }
        )
        val list = root.optJSONArray("messages")
        if (list != null) {
            for (i in 0 until list.length()) {
                val message = list.getJSONObject(i)
                val signals = ArrayList<SignalSpec>()
                val rawSignals = message.optJSONArray("signals")
                if (rawSignals != null) {
                    for (j in 0 until rawSignals.length()) {
                        val s = rawSignals.getJSONObject(j)
                        signals += SignalSpec(
                            s.optString("name"),
                            s.optInt("startbit"),
                            s.optInt("bitlength"),
                            s.optString("endianess", "intel").lowercase() == "intel",
                            s.optDouble("scaling", 1.0),
                            s.optDouble("offset", 0.0),
                            s.optBoolean("signed", false)
                        )
                    }
                }
                messages[message.optInt("id")] = signals
            }
        }
    }

    fun decode(frame: ByteArray): DecodedFrame? {
        if (frame.size < 16) return null
        val rawId = ((frame[0].toInt() and 0xff) shl 24) or
            ((frame[1].toInt() and 0xff) shl 16) or
            ((frame[2].toInt() and 0xff) shl 8) or
            (frame[3].toInt() and 0xff)
        val id = rawId and 0x1FFFFFFF
        val payload = frame.copyOfRange(8, 16)
        val values = messages[id].orEmpty().associate { it.name to extract(payload, it) }
        return DecodedFrame(id, rawId, values)
    }

    private fun extract(data: ByteArray, spec: SignalSpec): Double {
        var raw = 0L
        if (spec.intel) {
            for (i in 0 until spec.length) {
                val bit = spec.start + i
                if (bit / 8 < data.size) {
                    raw = raw or ((((data[bit / 8].toInt() ushr (bit % 8)) and 1).toLong()) shl i)
                }
            }
        } else {
            var bit = spec.start
            repeat(spec.length) {
                if (bit / 8 < data.size) {
                    raw = (raw shl 1) or ((data[bit / 8].toInt() ushr (7 - bit % 8)) and 1).toLong()
                }
                bit += if (bit % 8 == 0) 15 else -1
            }
        }
        if (spec.signed && spec.length < 64 && raw and (1L shl (spec.length - 1)) != 0L) {
            raw -= 1L shl spec.length
        }
        return raw * spec.scale + spec.offset
    }
}
