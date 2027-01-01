package com.genie.tts.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class ProsodyCacheTest {
    @Test
    fun fp16LoadsTheOriginalFileWithoutWritingFp32() {
        val files = tempDir()
        sparse(Prosody.modelFile(files), Prosody.MODEL_BYTES)
        val leftover = sparse(Prosody.fp32File(files), Prosody.FP32_BYTES)
        File(leftover.parentFile, "model_fp32.stamp").writeText("1\n2\n")
        val loaded = ProsodyCache.inferenceFile(files)
        assertEquals(Prosody.modelFile(files), loaded)
        assertTrue(Prosody.fp16Ready(files))
        assertFalse(Prosody.fp32File(files).exists())
        assertFalse(File(files, "roberta/model_fp32.stamp").exists())
    }

    @Test
    fun fp32LoadsTheImportedFile() {
        val files = tempDir()
        sparse(Prosody.fp32File(files), Prosody.FP32_BYTES)
        val loaded = ProsodyCache.inferenceFile(files)
        assertEquals(Prosody.fp32File(files), loaded)
        assertTrue(Prosody.fp32Ready(files))
        assertFalse(Prosody.modelFile(files).exists())
    }

    @Test
    fun int8LoadsTheImportedFile() {
        val files = tempDir()
        sparse(Prosody.int8File(files), Prosody.INT8_BYTES)
        val loaded = ProsodyCache.inferenceFile(files)
        assertEquals(Prosody.int8File(files), loaded)
        assertTrue(Prosody.int8Ready(files))
        assertFalse(Prosody.modelFile(files).exists())
        assertFalse(Prosody.fp32File(files).exists())
    }

    private fun tempDir(): File {
        val dir = File.createTempFile("prosody", "cache").apply {
            delete()
            mkdirs()
        }
        dir.deleteOnExit()
        File(dir, "roberta").mkdirs()
        return dir
    }

    private fun sparse(file: File, bytes: Long): File {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(bytes) }
        return file
    }
}
