package com.genie.tts.speech

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把韵律 ONNX 里的 fp16 权重和 Cast 改成 fp32。
 * 按字段流式改写，不把整份模型读进内存。
 */
internal object OnnxFp16 {
    private const val FLOAT = 1
    private const val FLOAT16 = 10
    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LEN = 2
    private const val WIRE_FIXED32 = 5

    fun convert(source: File, dest: File) {
        val graph = File(dest.parentFile, dest.name + ".graph")
        try {
            FileInputStream(source).use { raw ->
                BufferedInputStream(raw, 256 * 1024).use { input ->
                    FileOutputStream(graph).use { graphOut ->
                        BufferedOutputStream(graphOut, 256 * 1024).use { graphBuf ->
                            rewriteModel(input, dest, graph, graphBuf)
                        }
                    }
                }
            }
        } finally {
            graph.delete()
        }
    }

    private fun rewriteModel(input: InputStream, dest: File, graphFile: File, graphOut: OutputStream) {
        val parts = ArrayList<ByteArray>()
        var sawGraph = false
        while (true) {
            val tag = readTag(input) ?: break
            if (tag.field == 7 && tag.wire == WIRE_LEN) {
                if (sawGraph) error("韵律模型里有多份计算图")
                sawGraph = true
                val slice = Slice(input, readVarint(input))
                rewriteGraph(slice, graphOut)
                graphOut.flush()
                if (slice.left != 0L) error("韵律模型计算图没有读完")
                parts.add(ByteArray(0))
            } else {
                parts.add(readFieldBytes(input, tag))
            }
        }
        if (!sawGraph) error("韵律模型里没有计算图")
        FileOutputStream(dest).use { raw ->
            BufferedOutputStream(raw, 256 * 1024).use { output ->
                var graphWritten = false
                for (part in parts) {
                    if (part.isEmpty() && !graphWritten) {
                        writeTag(output, 7, WIRE_LEN)
                        writeVarint(output, graphFile.length())
                        graphFile.inputStream().use { it.copyTo(output, 256 * 1024) }
                        graphWritten = true
                    } else if (part.isNotEmpty()) {
                        output.write(part)
                    }
                }
            }
        }
    }

    private fun rewriteGraph(input: InputStream, output: OutputStream) {
        while (true) {
            val tag = readTag(input) ?: break
            when {
                tag.field == 1 && tag.wire == WIRE_LEN -> {
                    val node = readBytes(input, readVarint(input))
                    writeLen(output, 1, rewriteNode(node))
                }
                tag.field == 5 && tag.wire == WIRE_LEN -> {
                    val tensor = readBytes(input, readVarint(input))
                    writeLen(output, 5, rewriteTensor(tensor))
                }
                tag.field == 13 -> skip(input, tag.wire)
                tag.field == 15 -> error("韵律模型含有稀疏权重，不能转成 fp32")
                else -> output.write(readFieldBytes(input, tag))
            }
        }
    }

    private fun rewriteNode(node: ByteArray): ByteArray {
        val input = node.inputStream()
        val output = ByteArrayOutputStream(node.size + 16)
        while (true) {
            val tag = readTag(input) ?: break
            if (tag.field == 5 && tag.wire == WIRE_LEN) {
                val attribute = readBytes(input, readVarint(input))
                writeLen(output, 5, rewriteAttribute(attribute))
            } else {
                output.write(readFieldBytes(input, tag))
            }
        }
        return output.toByteArray()
    }

    private fun rewriteAttribute(attribute: ByteArray): ByteArray {
        val fields = readFields(attribute)
        val name = fields.firstOrNull { it.field == 1 && it.wire == WIRE_LEN }?.let { payloadString(it.bytes) }
        val output = ByteArrayOutputStream(attribute.size + 16)
        for (field in fields) {
            when {
                name == "to" && field.field == 3 && field.wire == WIRE_VARINT && field.varint == FLOAT16.toLong() -> {
                    writeTag(output, 3, WIRE_VARINT)
                    writeVarint(output, FLOAT.toLong())
                }
                field.field == 5 && field.wire == WIRE_LEN -> writeLen(output, 5, rewriteTensor(field.bytes))
                field.field == 6 && field.wire == WIRE_LEN -> {
                    val graph = ByteArrayOutputStream()
                    rewriteGraph(field.bytes.inputStream(), graph)
                    writeLen(output, 6, graph.toByteArray())
                }
                field.field == 10 && field.wire == WIRE_LEN -> writeLen(output, 10, rewriteTensor(field.bytes))
                field.field == 11 && field.wire == WIRE_LEN -> {
                    val graph = ByteArrayOutputStream()
                    rewriteGraph(field.bytes.inputStream(), graph)
                    writeLen(output, 11, graph.toByteArray())
                }
                else -> output.write(field.raw)
            }
        }
        return output.toByteArray()
    }

    private fun rewriteTensor(tensor: ByteArray): ByteArray {
        val fields = readFields(tensor)
        val dataType = fields.firstOrNull { it.field == 2 && it.wire == WIRE_VARINT }?.varint?.toInt()
        if (dataType != FLOAT16) return tensor
        if (fields.any { it.field == 13 || it.field == 14 }) error("韵律模型权重在外部文件里，不能转成 fp32")
        val raw = fields.firstOrNull { it.field == 9 && it.wire == WIRE_LEN }?.bytes
        val packed = fields.filter { it.field == 5 }
        val halves = when {
            raw != null && raw.isNotEmpty() -> raw
            packed.isNotEmpty() -> packHalfBits(packed)
            else -> error("韵律模型里的 fp16 权重没有数据")
        }
        if (halves.size % 2 != 0) error("韵律模型里的 fp16 权重长度不对")
        val floats = ByteArray(halves.size * 2)
        val out = ByteBuffer.wrap(floats).order(ByteOrder.LITTLE_ENDIAN)
        var index = 0
        while (index < halves.size) {
            val bits = (halves[index].toInt() and 0xff) or ((halves[index + 1].toInt() and 0xff) shl 8)
            out.putFloat(halfBitsToFloat(bits))
            index += 2
        }
        val output = ByteArrayOutputStream(tensor.size + floats.size)
        var wroteType = false
        var wroteRaw = false
        for (field in fields) {
            when (field.field) {
                2 -> {
                    if (!wroteType) {
                        writeTag(output, 2, WIRE_VARINT)
                        writeVarint(output, FLOAT.toLong())
                        wroteType = true
                    }
                }
                5, 9 -> {
                    if (!wroteRaw) {
                        writeLen(output, 9, floats)
                        wroteRaw = true
                    }
                }
                else -> output.write(field.raw)
            }
        }
        if (!wroteType) {
            writeTag(output, 2, WIRE_VARINT)
            writeVarint(output, FLOAT.toLong())
        }
        if (!wroteRaw) writeLen(output, 9, floats)
        return output.toByteArray()
    }

    private fun packHalfBits(fields: List<Field>): ByteArray {
        val values = ArrayList<Int>()
        for (field in fields) {
            if (field.wire == WIRE_LEN) {
                val input = field.bytes.inputStream()
                while (true) {
                    val tag = readTag(input) ?: break
                    if (tag.wire != WIRE_VARINT) error("韵律模型里的 fp16 权重编码不对")
                    values.add(readVarint(input).toInt())
                }
            } else if (field.wire == WIRE_VARINT) {
                values.add(field.varint.toInt())
            } else if (field.wire == WIRE_FIXED32) {
                values.add(field.fixed32)
            } else {
                error("韵律模型里的 fp16 权重编码不对")
            }
        }
        val bytes = ByteArray(values.size * 2)
        for (i in values.indices) {
            val bits = values[i] and 0xffff
            bytes[i * 2] = bits.toByte()
            bytes[i * 2 + 1] = (bits shr 8).toByte()
        }
        return bytes
    }

    internal fun halfBitsToFloat(bits: Int): Float {
        val half = bits and 0xffff
        val sign = (half ushr 15) and 1
        var exp = (half ushr 10) and 0x1f
        var mant = half and 0x3ff
        val out: Int
        if (exp == 0) {
            if (mant == 0) {
                out = sign shl 31
            } else {
                exp = 1
                while (mant and 0x400 == 0) {
                    mant = mant shl 1
                    exp -= 1
                }
                mant = mant and 0x3ff
                out = (sign shl 31) or ((exp + (127 - 15)) shl 23) or (mant shl 13)
            }
        } else if (exp == 31) {
            out = (sign shl 31) or (0xff shl 23) or (mant shl 13)
        } else {
            out = (sign shl 31) or ((exp + (127 - 15)) shl 23) or (mant shl 13)
        }
        return Float.fromBits(out)
    }

    private class Field(
        val field: Int,
        val wire: Int,
        val raw: ByteArray,
        val bytes: ByteArray,
        val varint: Long,
        val fixed32: Int,
    )

    private fun readFields(message: ByteArray): List<Field> {
        val input = message.inputStream()
        val fields = ArrayList<Field>()
        while (true) {
            val start = message.size - input.available()
            val tag = readTag(input) ?: break
            var bytes = ByteArray(0)
            var varint = 0L
            var fixed32 = 0
            when (tag.wire) {
                WIRE_VARINT -> varint = readVarint(input)
                WIRE_FIXED64 -> readExact(input, 8)
                WIRE_LEN -> bytes = readBytes(input, readVarint(input))
                WIRE_FIXED32 -> {
                    val raw = readExact(input, 4)
                    fixed32 = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).int
                }
                else -> error("韵律模型字段编码不对")
            }
            val end = message.size - input.available()
            fields.add(Field(tag.field, tag.wire, message.copyOfRange(start, end), bytes, varint, fixed32))
        }
        return fields
    }

    private fun payloadString(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8)

    private class Tag(val field: Int, val wire: Int)

    private fun readTag(input: InputStream): Tag? {
        val first = input.read()
        if (first < 0) return null
        val key = readVarint(input, first)
        val field = (key ushr 3).toInt()
        val wire = (key and 7L).toInt()
        if (field <= 0) error("韵律模型字段编号不对")
        return Tag(field, wire)
    }

    private fun readFieldBytes(input: InputStream, tag: Tag): ByteArray {
        val output = ByteArrayOutputStream()
        writeTag(output, tag.field, tag.wire)
        when (tag.wire) {
            WIRE_VARINT -> writeVarint(output, readVarint(input))
            WIRE_FIXED64 -> output.write(readExact(input, 8))
            WIRE_LEN -> {
                val length = readVarint(input)
                writeVarint(output, length)
                copyExact(input, output, length)
            }
            WIRE_FIXED32 -> output.write(readExact(input, 4))
            else -> error("韵律模型字段编码不对")
        }
        return output.toByteArray()
    }

    private fun skip(input: InputStream, wire: Int) {
        when (wire) {
            WIRE_VARINT -> readVarint(input)
            WIRE_FIXED64 -> readExact(input, 8)
            WIRE_LEN -> skipExact(input, readVarint(input))
            WIRE_FIXED32 -> readExact(input, 4)
            else -> error("韵律模型字段编码不对")
        }
    }

    private fun readVarint(input: InputStream, first: Int = -1): Long {
        var shift = 0
        var result = 0L
        var next = if (first >= 0) first else input.read()
        while (true) {
            if (next < 0) throw EOFException("韵律模型提前结束")
            result = result or ((next.toLong() and 0x7f) shl shift)
            if (next and 0x80 == 0) return result
            shift += 7
            if (shift > 63) error("韵律模型整数太长")
            next = input.read()
        }
    }

    private fun writeTag(output: OutputStream, field: Int, wire: Int) {
        writeVarint(output, ((field shl 3) or wire).toLong())
    }

    private fun writeVarint(output: OutputStream, value: Long) {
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

    private fun writeLen(output: OutputStream, field: Int, payload: ByteArray) {
        writeTag(output, field, WIRE_LEN)
        writeVarint(output, payload.size.toLong())
        output.write(payload)
    }

    private fun readBytes(input: InputStream, length: Long): ByteArray {
        if (length < 0 || length > 64L * 1024 * 1024) error("韵律模型字段太大")
        return readExact(input, length.toInt())
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            if (count < 0) throw EOFException("韵律模型提前结束")
            offset += count
        }
        return bytes
    }

    private fun copyExact(input: InputStream, output: OutputStream, length: Long) {
        val buffer = ByteArray(256 * 1024)
        var left = length
        while (left > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (count < 0) throw EOFException("韵律模型提前结束")
            output.write(buffer, 0, count)
            left -= count
        }
    }

    private fun skipExact(input: InputStream, length: Long) {
        var left = length
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else if (input.read() < 0) {
                throw EOFException("韵律模型提前结束")
            } else {
                left -= 1
            }
        }
    }

    private class Slice(private val input: InputStream, var left: Long) : InputStream() {
        override fun read(): Int {
            if (left <= 0) return -1
            val value = input.read()
            if (value >= 0) left -= 1
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (left <= 0) return -1
            val count = input.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (count > 0) left -= count
            return count
        }
    }
}
