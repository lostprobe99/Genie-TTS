package com.genie.tts.speech

import com.genie.tts.R
import com.genie.tts.core.shown
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

object ProsodyPack {
    fun importZip(filesDir: File, input: InputStream) {
        val staging = File(filesDir, "prosody-staging").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            unzip(input, staging)
            val model = staging.walkTopDown().firstOrNull {
                it.isFile && Prosody.isModelFile(it.name)
            } ?: run {
                val leftover = staging.walkTopDown().any { it.isFile && it.name == Prosody.FILE_NAME }
                if (leftover) {
                    shown(R.string.prosody_fp16_rejected, "不再支持 fp16 韵律模型，请导入 fp32 或 int8")
                }
                shown(
                    R.string.prosody_zip_missing_model,
                    "韵律模型包中缺少 ${Prosody.FP32_FILE_NAME} 或 ${Prosody.INT8_FILE_NAME}",
                    "${Prosody.FP32_FILE_NAME} 或 ${Prosody.INT8_FILE_NAME}",
                )
            }
            val manifest = staging.walkTopDown().firstOrNull { it.isFile && it.name == "manifest.json" }
            if (manifest != null) {
                val json = JSONObject(manifest.readText())
                if (json.optString("id") != "prosody") shown(R.string.prosody_not_pack, "该文件不是韵律模型包")
                val declared = json.optString("file")
                if (declared.isNotBlank() && declared != model.name) {
                    shown(R.string.prosody_not_pack, "该文件不是韵律模型包")
                }
                if (json.optLong("size") != Prosody.expectedBytes(model.name)) {
                    shown(R.string.prosody_manifest_size, "韵律模型包说明里的大小不对")
                }
            }
            install(filesDir, model)
        } finally {
            staging.deleteRecursively()
        }
    }

    fun importFile(filesDir: File, input: InputStream, displayName: String) {
        if (displayName.endsWith(".onnx", ignoreCase = true)) {
            val temp = File(filesDir, "roberta/import.onnx")
            temp.parentFile?.mkdirs()
            temp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
            try {
                install(filesDir, temp)
            } finally {
                temp.delete()
            }
        } else {
            importZip(filesDir, input)
        }
    }

    fun delete(filesDir: File) {
        Prosody.modelFile(filesDir).parentFile?.deleteRecursively()
    }

    fun download(filesDir: File, onProgress: (done: Long, total: Long) -> Unit) {
        shown(
            R.string.prosody_download_stopped,
            "应用内不再下载韵律包，请从本地导入 fp32 或 int8",
        )
    }

    private fun install(filesDir: File, model: File) {
        val destName = installedName(model.length())
        val dest = File(filesDir, "roberta/$destName")
        dest.parentFile?.mkdirs()
        Prosody.modelFile(filesDir).delete()
        Prosody.fp32File(filesDir).delete()
        ProsodyCache.drop(filesDir)
        val temp = File(dest.parentFile, "${dest.name}.part")
        model.copyTo(temp, overwrite = true)
        if (dest.exists() && !dest.delete()) shown(R.string.prosody_cannot_replace, "无法替换韵律模型，请重试")
        if (!temp.renameTo(dest)) shown(R.string.prosody_cannot_save, "无法保存韵律模型，请重试")
    }

    private fun installedName(bytes: Long): String = when (bytes) {
        Prosody.FP32_BYTES -> Prosody.FP32_FILE_NAME
        Prosody.INT8_BYTES -> Prosody.INT8_FILE_NAME
        Prosody.MODEL_BYTES -> shown(
            R.string.prosody_fp16_rejected,
            "不再支持 fp16 韵律模型，请导入 fp32 或 int8",
        )
        else -> shown(
            R.string.prosody_model_size,
            "韵律模型大小是 $bytes 字节，应为 ${Prosody.FP32_BYTES} 或 ${Prosody.INT8_BYTES}",
            bytes,
            Prosody.FP32_BYTES,
            Prosody.INT8_BYTES,
        )
    }

    private fun unzip(input: InputStream, root: File) {
        var written = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name.trimStart('/', '\\').replace('\\', '/')
                if (name.isEmpty() || name.split('/').any { it == ".." }) shown(R.string.zip_unsafe, "压缩包路径不安全")
                val dest = File(root, name)
                dest.parentFile?.mkdirs()
                val rootPath = root.canonicalPath + File.separator
                if (!dest.canonicalPath.startsWith(rootPath)) shown(R.string.zip_unsafe, "压缩包路径不安全")
                dest.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        written += count
                        if (written > 2_000_000_000L) shown(R.string.zip_too_large, "压缩包过大")
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
    }
}
