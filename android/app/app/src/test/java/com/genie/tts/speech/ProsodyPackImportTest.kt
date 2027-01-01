package com.genie.tts.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ProsodyPackImportTest {
    @Test
    fun fp32ImportIsReadyWithoutConversion() {
        val files = tempDir()
        val model = sparse(File(files, "picked.onnx"), Prosody.FP32_BYTES)
        ProsodyPack.importFile(files, model.inputStream(), Prosody.FP32_FILE_NAME)
        assertTrue(Prosody.isReady(files))
        assertTrue(Prosody.fp32Ready(files))
        assertFalse(Prosody.modelFile(files).exists())
        assertEquals(Prosody.FP32_FILE_NAME, Prosody.installedFile(files).name)
        val loaded = ProsodyCache.inferenceFile(files)
        assertEquals(Prosody.fp32File(files), loaded)
        assertFalse(File(files, "roberta/model_fp32.stamp").exists())
    }

    @Test
    fun fp16ImportStaysOnTheExistingFile() {
        val files = tempDir()
        val model = sparse(File(files, "picked.onnx"), Prosody.MODEL_BYTES)
        ProsodyPack.importFile(files, model.inputStream(), Prosody.FILE_NAME)
        assertTrue(Prosody.fp16Ready(files))
        assertFalse(Prosody.fp32Ready(files))
        assertEquals(Prosody.FILE_NAME, Prosody.installedFile(files).name)
        assertEquals(Prosody.modelFile(files), ProsodyCache.inferenceFile(files))
        assertFalse(Prosody.fp32File(files).exists())
        assertFalse(Prosody.int8File(files).exists())
    }

    @Test
    fun int8ImportLoadsTheInt8File() {
        val files = tempDir()
        val model = sparse(File(files, "picked.onnx"), Prosody.INT8_BYTES)
        ProsodyPack.importFile(files, model.inputStream(), Prosody.INT8_FILE_NAME)
        assertTrue(Prosody.isReady(files))
        assertTrue(Prosody.int8Ready(files))
        assertFalse(Prosody.fp16Ready(files))
        assertFalse(Prosody.fp32Ready(files))
        assertEquals(Prosody.INT8_FILE_NAME, Prosody.installedFile(files).name)
        assertEquals(Prosody.int8File(files), ProsodyCache.inferenceFile(files))
    }

    @Test
    fun int8ZipInstallsTheInt8File() {
        val files = tempDir()
        val zip = File(files, "prosody-int8.zip")
        writeZip(zip, Prosody.INT8_FILE_NAME, Prosody.INT8_BYTES)
        ProsodyPack.importZip(files, zip.inputStream())
        assertTrue(Prosody.int8Ready(files))
        assertEquals(Prosody.INT8_BYTES, Prosody.int8File(files).length())
    }

    @Test
    fun fp32ZipInstallsTheFp32File() {
        val files = tempDir()
        val zip = File(files, "prosody-fp32.zip")
        writeZip(zip, Prosody.FP32_FILE_NAME, Prosody.FP32_BYTES)
        ProsodyPack.importZip(files, zip.inputStream())
        assertTrue(Prosody.fp32Ready(files))
        assertEquals(Prosody.FP32_BYTES, Prosody.fp32File(files).length())
    }

    @Test
    fun wrongSizeIsRejected() {
        val files = tempDir()
        val model = File(files, "bad.onnx").apply { writeBytes(ByteArray(16)) }
        val error = runCatching {
            ProsodyPack.importFile(files, model.inputStream(), Prosody.FP32_FILE_NAME)
        }.exceptionOrNull()
        assertTrue(error is com.genie.tts.core.AppFailure.Shown)
        assertFalse(Prosody.isReady(files))
    }

    private fun tempDir(): File {
        val dir = File.createTempFile("prosody-pack", "dir").apply {
            delete()
            mkdirs()
        }
        dir.deleteOnExit()
        return dir
    }

    private fun sparse(file: File, bytes: Long): File {
        RandomAccessFile(file, "rw").use { it.setLength(bytes) }
        return file
    }

    private fun writeZip(zip: File, name: String, bytes: Long) {
        val model = sparse(File(zip.parentFile, name), bytes)
        ZipOutputStream(zip.outputStream()).use { output ->
            output.putNextEntry(ZipEntry("manifest.json"))
            output.write(
                """{"format":1,"id":"prosody","name":"韵律模型","file":"$name","size":$bytes}""".toByteArray(),
            )
            output.closeEntry()
            output.putNextEntry(ZipEntry(name))
            model.inputStream().use { it.copyTo(output, 256 * 1024) }
            output.closeEntry()
        }
    }
}
