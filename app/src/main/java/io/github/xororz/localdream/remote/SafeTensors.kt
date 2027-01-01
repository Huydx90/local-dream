package io.github.xororz.localdream.remote

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONArray
import org.json.JSONObject

/** A table of numbers, row by row. */
class Tensor(val name: String, val rows: Int, val columns: Int, val values: FloatArray)

/** Writes the safetensors format: the length of a JSON header, the header, the numbers. */
object SafeTensors {
    const val MAX_HALF = 65504f

    /** [tensors] as half floats. What is beyond their range becomes the largest there is. */
    fun encodeHalf(tensors: List<Tensor>, metadata: Map<String, String>): ByteArray {
        val header = JSONObject().put("__metadata__", JSONObject(metadata))
        var at = 0
        for (t in tensors) {
            require(t.values.size == t.rows * t.columns) { "${t.name}: ${t.values.size} is not ${t.rows} x ${t.columns}" }
            val end = at + t.values.size * 2
            header.put(
                t.name,
                JSONObject()
                    .put("dtype", "F16")
                    .put("shape", JSONArray(listOf(t.rows, t.columns)))
                    .put("data_offsets", JSONArray(listOf(at, end))),
            )
            at = end
        }
        // The numbers start at a multiple of 8, as the format asks for.
        val json = header.toString().toByteArray().let { it + ByteArray((8 - it.size % 8) % 8) { ' '.code.toByte() } }
        val out = ByteBuffer.allocate(8 + json.size + at).order(ByteOrder.LITTLE_ENDIAN)
        out.putLong(json.size.toLong()).put(json)
        for (t in tensors) for (v in t.values) out.putShort(toHalf(v))
        return out.array()
    }

    /** Rounds to the nearest half float, to the even one if there are two. */
    internal fun toHalf(value: Float): Short {
        require(value.isFinite()) { "not a number" }
        val bits = value.coerceIn(-MAX_HALF, MAX_HALF).toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exponent = ((bits ushr 23) and 0xFF) - 127 + 15
        val mantissa = bits and 0x7FFFFF
        if (exponent < -10) return sign.toShort()
        // Below the normal range the leading 1 is written out, and shifted further.
        val shift = if (exponent > 0) 13 else 14 - exponent
        val exact = if (exponent > 0) (exponent shl 23) or mantissa else mantissa or 0x800000
        val rest = exact and ((1 shl shift) - 1)
        val half = 1 shl (shift - 1)
        var rounded = exact ushr shift
        if (rest > half || (rest == half && (rounded and 1) == 1)) rounded++
        return (sign or rounded).toShort()
    }
}
