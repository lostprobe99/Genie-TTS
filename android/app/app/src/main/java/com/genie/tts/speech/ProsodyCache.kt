package com.genie.tts.speech

import java.io.File

/** 韵律 fp32 缓存。转换失败时继续用原来的 fp16 文件。 */
internal object ProsodyCache {
    const val FILE_NAME = "model_fp32.onnx"
    private const val STAMP_NAME = "model_fp32.stamp"
    private val lock = Any()

    fun fp32File(caseDir: File): File = File(caseDir, "roberta/$FILE_NAME")

    fun drop(caseDir: File) {
        val dir = Prosody.modelFile(caseDir).parentFile ?: return
        File(dir, FILE_NAME).delete()
        File(dir, "$FILE_NAME.part").delete()
        File(dir, "$FILE_NAME.graph").delete()
        File(dir, STAMP_NAME).delete()
    }

    fun inferenceFile(caseDir: File, log: (warn: Boolean, message: String) -> Unit): File {
        if (Prosody.fp32Ready(caseDir)) return Prosody.fp32File(caseDir)
        val source = Prosody.modelFile(caseDir)
        if (!Prosody.fp16Ready(caseDir)) return source
        return prepare(source, fp32File(caseDir), log)
    }

    fun prepare(source: File, dest: File, log: (warn: Boolean, message: String) -> Unit): File = synchronized(lock) {
        if (cached(source, dest)) return dest
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            log(false, "正在把韵律模型转成 fp32")
            dest.parentFile?.mkdirs()
            part.delete()
            OnnxFp16.convert(source, part)
            if (dest.exists() && !dest.delete()) error("无法替换韵律 fp32 缓存")
            if (!part.renameTo(dest)) error("无法保存韵律 fp32 缓存")
            stampFile(dest).writeText("${source.length()}\n${dest.length()}\n")
            log(false, "韵律模型已转成 fp32")
            dest
        } catch (error: Exception) {
            part.delete()
            dest.delete()
            stampFile(dest).delete()
            File(dest.parentFile, dest.name + ".graph").delete()
            log(true, "韵律模型转成 fp32 失败，改用原来的 fp16：${error.message?.trim().orEmpty().ifBlank { "失败" }}")
            source
        }
    }

    private fun cached(source: File, dest: File): Boolean {
        val stamp = stampFile(dest)
        if (!dest.isFile || !stamp.isFile) return false
        val lines = stamp.readLines()
        if (lines.size < 2) return false
        return lines[0] == source.length().toString() && lines[1] == dest.length().toString() && dest.length() > 0L
    }

    private fun stampFile(dest: File): File = File(dest.parentFile, STAMP_NAME)
}
