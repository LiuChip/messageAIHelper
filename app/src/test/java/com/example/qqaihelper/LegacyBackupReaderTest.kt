package com.example.qqaihelper

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertThrows
import org.junit.Test

class LegacyBackupReaderTest {
    @Test
    fun rejectsDuplicatePreferenceEntriesInLegacyZip() {
        val archive = zipOf(
            "prefs.json" to "{}".toByteArray(),
            "memo_list.txt" to "摘要：旧备忘".toByteArray(),
            "first.json" to "{}".toByteArray()
        ).renameZipEntry("first.json", "prefs.json")

        assertThrows(IllegalArgumentException::class.java) {
            readLegacyZip(archive)
        }
    }

    private fun readLegacyZip(archive: ByteArray): String {
        val method = DataImporter::class.java.getDeclaredMethod("readLegacyZip", InputStream::class.java)
            .apply { isAccessible = true }
        return try {
            method.invoke(DataImporter, ByteArrayInputStream(archive)) as String
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun ByteArray.renameZipEntry(original: String, replacement: String): ByteArray = apply {
        val from = original.toByteArray()
        val to = replacement.toByteArray()
        require(from.size == to.size)
        for (start in 0..size - from.size) {
            if (from.indices.all { this[start + it] == from[it] }) to.copyInto(this, start)
        }
    }
}
