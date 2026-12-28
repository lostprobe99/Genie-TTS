package com.genie.tts.speech

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ProsodyCacheTest {
    @Test
    fun halfBitsMatchKnownFloats() {
        assertEquals(0f, OnnxFp16.halfBitsToFloat(0x0000))
        assertEquals(1f, OnnxFp16.halfBitsToFloat(0x3c00))
        assertEquals(-2f, OnnxFp16.halfBitsToFloat(0xc000))
        assertEquals(0.5f, OnnxFp16.halfBitsToFloat(0x3800))
        assertTrue(OnnxFp16.halfBitsToFloat(0x7c00).isInfinite())
        assertTrue(OnnxFp16.halfBitsToFloat(0x7e00).isNaN())
        assertEquals(java.lang.Math.scalb(1.0, -24).toFloat(), OnnxFp16.halfBitsToFloat(0x0001))
    }

    @Test
    fun convertTurnsWeightsAndCastIntoFloat() {
        val dir = tempDir()
        val source = File(dir, "model_fp16.onnx")
        val dest = File(dir, "model_fp32.onnx")
        source.writeBytes(tinyFp16Model())
        OnnxFp16.convert(source, dest)
        val parsed = readModel(dest.readBytes())
        assertEquals(1, parsed.weightType)
        assertArrayEquals(floatArrayOf(1f, -2f), parsed.weights, 0f)
        assertEquals(1, parsed.castTo)
        assertFalse(parsed.hasValueInfo)
    }

    @Test
    fun prepareConvertsOnceAndFallsBackWhenTheFileIsBroken() {
        val dir = tempDir()
        val source = File(dir, "model_fp16.onnx")
        val dest = File(dir, "model_fp32.onnx")
        source.writeBytes(tinyFp16Model())
        val logs = mutableListOf<String>()
        val first = ProsodyCache.prepare(source, dest) { _, message -> logs += message }
        assertEquals(dest, first)
        assertTrue(dest.isFile)
        val written = dest.lastModified()
        val secondLogs = mutableListOf<String>()
        val second = ProsodyCache.prepare(source, dest) { _, message -> secondLogs += message }
        assertEquals(dest, second)
        assertEquals(written, dest.lastModified())
        assertTrue(secondLogs.isEmpty())
        assertTrue(logs.any { it == "韵律模型已转成 fp32" })

        val broken = File(dir, "broken.onnx")
        broken.writeBytes(byteArrayOf(1, 2, 3, 4))
        val brokenDest = File(dir, "broken_fp32.onnx")
        val failed = mutableListOf<String>()
        val fallback = ProsodyCache.prepare(broken, brokenDest) { warn, message ->
            if (warn) failed += message
        }
        assertEquals(broken, fallback)
        assertFalse(brokenDest.exists())
        assertTrue(failed.any { it.startsWith("韵律模型转成 fp32 失败，改用原来的 fp16：") })
    }

    private fun tempDir(): File {
        val dir = File.createTempFile("prosody", "cache").apply {
            delete()
            mkdirs()
        }
        dir.deleteOnExit()
        return dir
    }

    private fun tinyFp16Model(): ByteArray {
        val weight = tensor("w", intArrayOf(2), 10, halfBytes(0x3c00, 0xc000))
        val cast = node(
            op = "Cast",
            inputs = listOf("x"),
            outputs = listOf("y"),
            attribute = attributeInt("to", 10),
        )
        val graph = message(
            len(1, cast),
            len(5, weight),
            len(11, valueInfo("x", 7)),
            len(12, valueInfo("y", 10)),
            len(13, valueInfo("y", 10)),
        )
        return message(varint(1, 8), len(7, graph))
    }

    private data class Parsed(val weightType: Int, val weights: FloatArray, val castTo: Int, val hasValueInfo: Boolean)

    private fun readModel(bytes: ByteArray): Parsed {
        val graph = fields(bytes).first { it.field == 7 }.bytes
        val graphFields = fields(graph)
        val weight = fields(graphFields.first { it.field == 5 }.bytes)
        val type = weight.first { it.field == 2 }.varint.toInt()
        val raw = weight.first { it.field == 9 }.bytes
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val weights = FloatArray(raw.size / 4) { buffer.float }
        val node = fields(graphFields.first { it.field == 1 }.bytes)
        val attribute = fields(node.first { it.field == 5 }.bytes)
        val castTo = attribute.first { it.field == 3 }.varint.toInt()
        return Parsed(type, weights, castTo, graphFields.any { it.field == 13 })
    }

    private class Field(val field: Int, val bytes: ByteArray, val varint: Long)

    private fun fields(message: ByteArray): List<Field> {
        val input = message.inputStream()
        val out = ArrayList<Field>()
        while (true) {
            val first = input.read()
            if (first < 0) break
            val key = readVarint(input, first)
            val field = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> out.add(Field(field, ByteArray(0), readVarint(input, -1)))
                2 -> {
                    val length = readVarint(input, -1).toInt()
                    out.add(Field(field, input.readNBytes(length), 0))
                }
                else -> error("unexpected wire")
            }
        }
        return out
    }

    private fun readVarint(input: java.io.InputStream, first: Int): Long {
        var shift = 0
        var result = 0L
        var next = if (first >= 0) first else input.read()
        while (true) {
            result = result or ((next.toLong() and 0x7f) shl shift)
            if (next and 0x80 == 0) return result
            shift += 7
            next = input.read()
        }
    }

    private fun tensor(name: String, dims: IntArray, type: Int, raw: ByteArray): ByteArray {
        val parts = ArrayList<ByteArray>()
        for (dim in dims) parts.add(varint(1, dim.toLong()))
        parts.add(varint(2, type.toLong()))
        parts.add(len(8, name.toByteArray()))
        parts.add(len(9, raw))
        return concat(parts)
    }

    private fun node(op: String, inputs: List<String>, outputs: List<String>, attribute: ByteArray): ByteArray {
        val parts = ArrayList<ByteArray>()
        for (input in inputs) parts.add(len(1, input.toByteArray()))
        for (output in outputs) parts.add(len(2, output.toByteArray()))
        parts.add(len(4, op.toByteArray()))
        parts.add(len(5, attribute))
        return concat(parts)
    }

    private fun attributeInt(name: String, value: Int): ByteArray =
        concat(listOf(len(1, name.toByteArray()), varint(3, value.toLong()), varint(20, 2)))

    private fun valueInfo(name: String, elemType: Int): ByteArray {
        val tensor = concat(listOf(varint(1, elemType.toLong())))
        val type = len(1, tensor)
        return concat(listOf(len(1, name.toByteArray()), len(2, type)))
    }

    private fun halfBytes(vararg bits: Int): ByteArray {
        val bytes = ByteArray(bits.size * 2)
        for (i in bits.indices) {
            bytes[i * 2] = (bits[i] and 0xff).toByte()
            bytes[i * 2 + 1] = (bits[i] shr 8).toByte()
        }
        return bytes
    }

    private fun message(vararg parts: ByteArray): ByteArray = concat(parts.toList())

    private fun concat(parts: List<ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        for (part in parts) output.write(part)
        return output.toByteArray()
    }

    private fun varint(field: Int, value: Long): ByteArray {
        val output = ByteArrayOutputStream()
        writeVarint(output, ((field shl 3) or 0).toLong())
        writeVarint(output, value)
        return output.toByteArray()
    }

    private fun len(field: Int, payload: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        writeVarint(output, ((field shl 3) or 2).toLong())
        writeVarint(output, payload.size.toLong())
        output.write(payload)
        return output.toByteArray()
    }

    private fun writeVarint(output: ByteArrayOutputStream, value: Long) {
        var left = value
        while (true) {
            val bits = (left and 0x7f).toInt()
            left = left ushr 7
            if (left == 0L) {
                output.write(bits)
                return
            }
            output.write(bits or 0x80)
        }
    }
}
