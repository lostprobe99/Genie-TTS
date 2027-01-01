package com.genie.tts.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.genie.tts.R
import com.genie.tts.core.shown
import com.genie.tts.speech.g2p.BertAlign
import com.genie.tts.speech.g2p.BertTokenizer
import com.genie.tts.speech.g2p.PhoneResult
import java.io.File
import java.io.InputStream

/** Chinese RoBERTa session that fills text_bert. The reference bert stays untouched. */
class Prosody(
    private val env: OrtEnvironment,
    model: File,
    threads: Int,
    vocab: InputStream,
) : AutoCloseable {
    private val tokenizer = BertTokenizer.load(vocab)
    private val session: OrtSession

    init {
        val options = OrtSession.SessionOptions()
        try {
            options.setIntraOpNumThreads(threads)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            session = env.createSession(model.absolutePath, options)
        } finally {
            options.close()
        }
    }

    fun features(result: PhoneResult): FloatArray? {
        val ids = tokenizer.encode(result.normalized)
        if (ids.size != result.word2ph.size + 2) return null
        val (matrix, rows) = run(ids)
        return BertAlign.expand(matrix, rows, result.word2ph, result.ids.size)
    }

    private fun run(ids: IntArray): Pair<FloatArray, Int> {
        val shape = longArrayOf(1, ids.size.toLong())
        val inputs = hashMapOf(
            "input_ids" to OwnedTensor.fromLongs(shape, LongArray(ids.size) { ids[it].toLong() }).toTensor(env),
            "token_type_ids" to OwnedTensor.fromLongs(shape, LongArray(ids.size)).toTensor(env),
            "attention_mask" to OwnedTensor.fromLongs(shape, LongArray(ids.size) { 1L }).toTensor(env),
        )
        try {
            val result = session.run(inputs)
            try {
                val tensor = result.get(0) as OnnxTensor
                val info = tensor.info as TensorInfo
                val (rows, cols) = when (info.shape.size) {
                    2 -> info.shape[0].toInt() to info.shape[1].toInt()
                    3 -> {
                        if (info.shape[0] != 1L) shown(R.string.prosody_bad_batch, "韵律输出的 batch 不是 1")
                        info.shape[1].toInt() to info.shape[2].toInt()
                    }
                    else -> shown(R.string.prosody_bad_rank, "韵律输出维度不对")
                }
                if (cols != BertAlign.DIM) shown(R.string.prosody_bad_dim, "韵律维度是 $cols", cols)
                val buffer = tensor.floatBuffer
                buffer.rewind()
                val data = FloatArray(rows * cols)
                if (buffer.remaining() < data.size) shown(R.string.prosody_bad_length, "韵律输出长度对不上")
                buffer.get(data)
                return data to rows
            } finally {
                result.close()
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    override fun close() {
        session.close()
    }

    companion object {
        const val MODEL_BYTES = 599034176L
        const val FILE_NAME = "model_fp16.onnx"
        const val FP32_BYTES = 1197471083L
        const val FP32_FILE_NAME = "model_fp32.onnx"
        const val INT8_BYTES = 300826129L
        const val INT8_FILE_NAME = "model_int8.onnx"

        fun modelFile(caseDir: File): File = File(caseDir, "roberta/$FILE_NAME")

        fun fp32File(caseDir: File): File = File(caseDir, "roberta/$FP32_FILE_NAME")

        fun int8File(caseDir: File): File = File(caseDir, "roberta/$INT8_FILE_NAME")

        fun fp16Ready(caseDir: File): Boolean {
            val file = modelFile(caseDir)
            return file.isFile && file.length() == MODEL_BYTES
        }

        fun fp32Ready(caseDir: File): Boolean {
            val file = fp32File(caseDir)
            return file.isFile && file.length() == FP32_BYTES && !fp16Ready(caseDir)
        }

        fun int8Ready(caseDir: File): Boolean {
            val file = int8File(caseDir)
            return file.isFile && file.length() == INT8_BYTES && !fp16Ready(caseDir) && !fp32Ready(caseDir)
        }

        fun isReady(caseDir: File): Boolean = fp16Ready(caseDir) || fp32Ready(caseDir) || int8Ready(caseDir)

        fun installedFile(caseDir: File): File {
            if (fp16Ready(caseDir)) return modelFile(caseDir)
            if (fp32Ready(caseDir)) return fp32File(caseDir)
            if (int8Ready(caseDir)) return int8File(caseDir)
            val fp16 = modelFile(caseDir)
            if (fp16.isFile) return fp16
            val fp32 = fp32File(caseDir)
            if (fp32.isFile) return fp32
            val int8 = int8File(caseDir)
            if (int8.isFile) return int8
            return fp16
        }

        fun expectedBytes(fileName: String): Long = when (fileName) {
            FP32_FILE_NAME -> FP32_BYTES
            INT8_FILE_NAME -> INT8_BYTES
            else -> MODEL_BYTES
        }

        fun isModelFile(fileName: String): Boolean =
            fileName == FILE_NAME || fileName == FP32_FILE_NAME || fileName == INT8_FILE_NAME
    }
}
