package com.example

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveManagerTest {
    @Test
    fun zipRoundTripUsesAtomicFiles() {
        withTempDirectory { root ->
            val source = root.resolve("source.txt")
            Files.write(source, "hello archive".toByteArray())
            val archive = root.resolve("bundle.zip")
            val destination = root.resolve("unpacked")

            val created = ArchiveManager.createZip(listOf(source.toString()), archive.toString())
            assertTrue(created.message, created.success)
            assertTrue(Files.isRegularFile(archive))

            val extracted = ArchiveManager.extractArchive(archive.toString(), destination.toString())
            assertTrue(extracted.message, extracted.success)
            assertEquals("hello archive", String(Files.readAllBytes(destination.resolve("source.txt"))))
            Files.list(root).use { entries ->
                assertFalse(entries.anyMatch { it.fileName.toString().endsWith(".part") })
            }
        }
    }

    @Test
    fun tarGzipRoundTripReadsDeclaredEntrySize() {
        withTempDirectory { root ->
            val archive = root.resolve("bundle.tar.gz")
            val destination = root.resolve("unpacked")
            val tar = tarArchive(
                "folder/message.txt" to "tar payload".toByteArray(Charsets.UTF_8),
                "second.bin" to byteArrayOf(1, 2, 3, 4)
            )
            Files.newOutputStream(archive).use { output ->
                GZIPOutputStream(output).use { gzip -> gzip.write(tar) }
            }

            val result = ArchiveManager.extractArchive(archive.toString(), destination.toString())
            assertTrue(result.message, result.success)
            assertEquals("tar payload", String(Files.readAllBytes(destination.resolve("folder/message.txt"))))
            assertEquals(byteArrayOf(1, 2, 3, 4).toList(), Files.readAllBytes(destination.resolve("second.bin")).toList())
        }
    }

    @Test
    fun gzipRoundTripCreatesPayloadName() {
        withTempDirectory { root ->
            val archive = root.resolve("message.txt.gz")
            Files.newOutputStream(archive).use { output ->
                GZIPOutputStream(output).use { gzip -> gzip.write("gzip payload".toByteArray()) }
            }

            val destination = root.resolve("out")
            val result = ArchiveManager.extractArchive(archive.toString(), destination.toString())
            assertTrue(result.message, result.success)
            assertEquals("gzip payload", String(Files.readAllBytes(destination.resolve("message.txt"))))
        }
    }

    @Test
    fun traversalEntryIsRejectedBeforeWritingOutsideDestination() {
        withTempDirectory { root ->
            val archive = root.resolve("evil.zip")
            ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("../outside.txt"))
                zip.write("must not escape".toByteArray())
                zip.closeEntry()
            }

            val destination = root.resolve("out")
            val result = ArchiveManager.extractArchive(archive.toString(), destination.toString())
            assertFalse(result.success)
            assertFalse(Files.exists(root.parent.resolve("outside.txt")))
            assertFalse(Files.exists(destination.resolve("outside.txt")))
        }
    }

    @Test
    fun tarTraversalEntryIsRejected() {
        withTempDirectory { root ->
            val archive = root.resolve("evil.tar")
            Files.write(archive, tarArchive("../outside.txt" to "escape".toByteArray()))

            val destination = root.resolve("out")
            val result = ArchiveManager.extractArchive(archive.toString(), destination.toString())
            assertFalse(result.success)
            assertFalse(Files.exists(root.parent.resolve("outside.txt")))
            assertFalse(Files.exists(destination.resolve("outside.txt")))
        }
    }

    @Test
    fun destinationSymlinkIsRejected() {
        withTempDirectory { root ->
            val archive = root.resolve("source.zip")
            ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("payload.txt"))
                zip.write("payload".toByteArray())
                zip.closeEntry()
            }
            val outside = Files.createDirectory(root.resolve("outside"))
            val destinationLink = root.resolve("out-link")
            try {
                Files.createSymbolicLink(destinationLink, outside.fileName)
            } catch (_: UnsupportedOperationException) {
                return@withTempDirectory
            } catch (_: java.nio.file.FileSystemException) {
                return@withTempDirectory
            }

            val result = ArchiveManager.extractArchive(archive.toString(), destinationLink.toString())
            assertFalse(result.success)
            assertFalse(Files.exists(outside.resolve("payload.txt")))
        }
    }

    @Test
    fun zipSymlinkEntryIsRejected() {
        withTempDirectory { root ->
            val archive = root.resolve("symlink.zip")
            Files.write(archive, unixSymlinkZip("link", "target"))

            val result = ArchiveManager.extractArchive(archive.toString(), root.resolve("out").toString())
            assertFalse("Unexpected ZIP result: $result", result.success)
            assertFalse(Files.exists(root.resolve("out/link")))
        }
    }

    @Test
    fun corruptArchiveIsReported() {
        withTempDirectory { root ->
            val archive = root.resolve("broken.zip")
            Files.write(archive, byteArrayOf(1, 2, 3, 4, 5))
            val result = ArchiveManager.extractArchive(archive.toString(), root.resolve("out").toString())
            assertFalse("Unexpected ZIP result: $result", result.success)
        }
    }

    @Test
    fun unsupportedFormatsAreNotAdvertised() {
        assertTrue(ArchiveManager.isArchive("file.zip"))
        assertTrue(ArchiveManager.isArchive("file.tar.gz"))
        assertTrue(ArchiveManager.isArchive("file.tgz"))
        assertTrue(ArchiveManager.isArchive("file.gz"))
        assertFalse(ArchiveManager.isArchive("file.rar"))
        assertFalse(ArchiveManager.isArchive("file.7z"))
        assertFalse(ArchiveManager.isArchive("file.xz"))
    }

    @Test
    fun sourceSymlinkIsSkippedWhenCreatingZip() {
        withTempDirectory { root ->
            val target = root.resolve("target.txt")
            val link = root.resolve("link.txt")
            Files.write(target, "target".toByteArray())
            try {
                Files.createSymbolicLink(link, target.fileName)
            } catch (_: UnsupportedOperationException) {
                return@withTempDirectory
            } catch (_: java.nio.file.FileSystemException) {
                return@withTempDirectory
            }

            val result = ArchiveManager.createZip(listOf(link.toString()), root.resolve("out.zip").toString())
            assertFalse(result.success)
        }
    }

    private fun withTempDirectory(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("archive-manager-test-")
        try {
            block(directory)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun tarArchive(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        entries.forEach { (name, data) ->
            val header = ByteArray(512)
            writeAscii(header, 0, 100, name)
            writeOctal(header, 100, 8, 420)
            writeOctal(header, 108, 8, 0)
            writeOctal(header, 116, 8, 0)
            writeOctal(header, 124, 12, data.size.toLong())
            writeOctal(header, 136, 12, 0)
            header[156] = '0'.code.toByte()
            writeAscii(header, 257, 6, "ustar")
            writeAscii(header, 263, 2, "00")
            for (index in 148 until 156) header[index] = ' '.code.toByte()
            val checksum = header.sumOf { it.toInt() and 0xFF }
            writeAscii(header, 148, 6, checksum.toString(8).padStart(6, '0'))
            header[154] = 0
            header[155] = ' '.code.toByte()
            output.write(header)
            output.write(data)
            repeat((512 - data.size % 512) % 512) { output.write(0) }
        }
        output.write(ByteArray(1024))
        return output.toByteArray()
    }

    private fun writeAscii(buffer: ByteArray, offset: Int, length: Int, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        bytes.copyInto(buffer, offset, 0, minOf(bytes.size, length))
    }

    private fun writeOctal(buffer: ByteArray, offset: Int, length: Int, value: Long) {
        val text = value.toString(8).padStart(length - 1, '0')
        writeAscii(buffer, offset, length, text)
        buffer[offset + length - 1] = 0
    }

    private fun unixSymlinkZip(name: String, target: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(target.toByteArray())
            zip.closeEntry()
        }
        val bytes = output.toByteArray()
        var offset = 0
        while (offset + 4 <= bytes.size) {
            if (bytes[offset].toInt() and 0xFF == 0x50 &&
                bytes[offset + 1].toInt() and 0xFF == 0x4B &&
                bytes[offset + 2].toInt() and 0xFF == 0x01 &&
                bytes[offset + 3].toInt() and 0xFF == 0x02) {
                // version-made-by: Unix host + ZIP 2.0
                bytes[offset + 4] = 20
                bytes[offset + 5] = 3
                val externalAttributes = ((0xA000 or 0x1FF).toLong() shl 16) or 0xA000L
                for (index in 0 until 4) bytes[offset + 38 + index] = (externalAttributes ushr (index * 8)).toByte()
                return bytes
            }
            offset++
        }
        error("central directory not found")
    }
}
