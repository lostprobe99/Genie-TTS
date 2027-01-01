package com.genie.tts.speech

import java.io.File

/** 选出推理要用的韵律文件。fp16 直接用原来的文件，不再转成 fp32。 */
internal object ProsodyCache {
    const val FILE_NAME = "model_fp32.onnx"
    private const val STAMP_NAME = "model_fp32.stamp"

    fun fp32File(caseDir: File): File = File(caseDir, "roberta/$FILE_NAME")

    fun drop(caseDir: File) {
        val dir = Prosody.modelFile(caseDir).parentFile ?: return
        File(dir, FILE_NAME).delete()
        File(dir, "$FILE_NAME.part").delete()
        File(dir, "$FILE_NAME.graph").delete()
        File(dir, STAMP_NAME).delete()
        File(dir, Prosody.INT8_FILE_NAME).delete()
        File(dir, "${Prosody.INT8_FILE_NAME}.part").delete()
    }

    fun inferenceFile(caseDir: File): File {
        if (Prosody.fp16Ready(caseDir)) {
            drop(caseDir)
            return Prosody.modelFile(caseDir)
        }
        if (Prosody.fp32Ready(caseDir)) {
            Prosody.int8File(caseDir).delete()
            return Prosody.fp32File(caseDir)
        }
        if (Prosody.int8Ready(caseDir)) {
            dropFp32Cache(caseDir)
            return Prosody.int8File(caseDir)
        }
        return Prosody.modelFile(caseDir)
    }

    private fun dropFp32Cache(caseDir: File) {
        val dir = Prosody.modelFile(caseDir).parentFile ?: return
        File(dir, FILE_NAME).delete()
        File(dir, "$FILE_NAME.part").delete()
        File(dir, "$FILE_NAME.graph").delete()
        File(dir, STAMP_NAME).delete()
    }
}
