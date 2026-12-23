package com.example

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.AtomicMoveNotSupportedException
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Archive operations kept independent from the UI so they can be tested with local files. */
object ArchiveManager {
    private const val MAX_ENTRY_BYTES = 512L * 1024L * 1024L
    private const val MAX_TOTAL_BYTES = 2L * 1024L * 1024L * 1024L
    private const val MAX_ENTRIES = 100_000
    private const val BUFFER_SIZE = 64 * 1024

    data class Result(val success: Boolean, val message: String, val outputPath: String? = null)

    fun isArchive(path: String): Boolean {
        val name = File(path).name.lowercase(Locale.ROOT)
        return name.endsWith(".zip") || name.endsWith(".tar") || name.endsWith(".tar.gz") ||
            name.endsWith(".tgz") || name.endsWith(".gz")
    }

    fun extractArchive(archivePath: String, destinationPath: String): Result {
        val archive = File(archivePath)
        if (!isRegularFileWithoutLinks(archive)) {
            return Result(false, "Архив не найден или является символической ссылкой")
        }

        val destination = File(destinationPath)
        return try {
            val lower = archive.name.lowercase(Locale.ROOT)
            if (!lower.endsWith(".zip") && !lower.endsWith(".tar") &&
                !lower.endsWith(".tar.gz") && !lower.endsWith(".tgz") && !lower.endsWith(".gz")) {
                return Result(false, "Неподдерживаемый формат архива")
            }
            prepareDestination(destination)
            when {
                lower.endsWith(".zip") -> extractZip(archive, destination)
                lower.endsWith(".tar.gz") || lower.endsWith(".tgz") ->
                    openWithoutFollowingLinks(archive).use { GZIPInputStream(BufferedInputStream(it)).use { input -> extractTar(input, destination) } }
                lower.endsWith(".tar") -> openWithoutFollowingLinks(archive).use { extractTar(BufferedInputStream(it), destination) }
                lower.endsWith(".gz") -> extractGzip(archive, destination)
                else -> error("unsupported archive extension")
            }
        } catch (e: SecurityException) {
            Result(false, e.message ?: "Недопустимый путь в архиве")
        } catch (e: Exception) {
            Result(false, "Ошибка распаковки: ${e.message ?: "повреждённый архив"}")
        }
    }

    fun createZip(sourcePaths: List<String>, destinationPath: String): Result {
        if (sourcePaths.isEmpty()) return Result(false, "Нет файлов для архивирования")
        val destination = File(destinationPath)
        return try {
            val parent = destination.parentFile ?: return Result(false, "Недопустимый путь архива")
            if (!prepareParent(parent)) return Result(false, "Не удалось создать папку назначения")
            if (Files.isSymbolicLink(destination.toPath())) {
                return Result(false, "Файл назначения является символической ссылкой")
            }
            val destinationCanonical = destination.canonicalFile
            val temporary = File.createTempFile(".root-archive-", ".part", parent)
            try {
                var count = 0
                ZipOutputStream(BufferedOutputStream(FileOutputStream(temporary))).use { output ->
                    val usedNames = HashSet<String>()
                    for (sourcePath in sourcePaths) {
                        val source = File(sourcePath)
                        if (!Files.exists(source.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                            Files.isSymbolicLink(source.toPath()) || source.canonicalFile == destinationCanonical) {
                            continue
                        }
                        val rootName = uniqueName(source.name, usedNames)
                        count += addToZip(source, rootName, destinationCanonical, output, usedNames)
                    }
                }

                if (count == 0) {
                    Result(false, "Нет доступных файлов для архивирования")
                } else {
                    replaceAtomically(temporary.toPath(), destination.toPath())
                    Result(true, "Архив создан: ${destination.name}", destination.absolutePath)
                }
            } finally {
                temporary.delete()
            }
        } catch (e: Exception) {
            Result(false, "Ошибка создания ZIP: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun extractZip(archive: File, destination: File): Result {
        var count = 0
        var total = 0L
        if (zipContainsSymlink(archive)) {
            throw SecurityException("Символические ссылки в архиве запрещены")
        }
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val output = safeOutput(destination, entry.name)
                if (entry.isDirectory) {
                    ensureDirectory(output)
                } else {
                    val expected = entry.size
                    if (expected > MAX_ENTRY_BYTES) throw IOException("Слишком большой файл в архиве")
                    zip.getInputStream(entry).use { input ->
                        val copied = copyEntry(input, output, expected, total)
                        total += copied
                        if (total > MAX_TOTAL_BYTES) throw IOException("Превышен общий размер распаковки")
                    }
                    count++
                }
            }
        }
        return Result(true, "Распаковано файлов: $count", destination.absolutePath)
    }

    private fun extractGzip(archive: File, destination: File): Result {
        val outputName = archive.name.removeSuffixIgnoreCase(".gz").ifBlank { "extracted" }
        val output = safeOutput(destination, outputName)
        openWithoutFollowingLinks(archive).use { input ->
            GZIPInputStream(BufferedInputStream(input)).use { gzip ->
                copyEntry(gzip, output, -1L, 0L)
            }
        }
        return Result(true, "Распакован файл: ${output.name}", destination.absolutePath)
    }

    private fun extractTar(input: InputStream, destination: File): Result {
        val header = ByteArray(512)
        var count = 0
        var total = 0L
        while (true) {
            readFully(input, header)
            if (header.all { it == 0.toByte() }) break
            if (count >= MAX_ENTRIES) throw IOException("Превышен лимит записей TAR")
            validateTarChecksum(header)
            val name = tarString(header, 0, 100)
            val prefix = tarString(header, 345, 155)
            val entryName = if (prefix.isBlank()) name else "$prefix/$name"
            val size = tarSize(header, 124, 12)
            val type = header[156].toInt().toChar()
            if (size < 0 || size > MAX_ENTRY_BYTES || total + size > MAX_TOTAL_BYTES) {
                throw IOException("Недопустимый размер записи в TAR")
            }
            when (type) {
                '5' -> {
                    if (size != 0L) throw IOException("TAR-запись каталога содержит данные")
                    ensureDirectory(safeOutput(destination, entryName))
                    count++
                }
                '0', '\u0000' -> {
                    val output = safeOutput(destination, entryName)
                    copyEntry(input, output, size, total)
                    count++
                    total += size
                }
                'x', 'g', 'L', 'K' ->
                    throw IOException("Расширенные PAX/GNU-записи TAR пока не поддерживаются")
                else -> throw SecurityException("Неподдерживаемая или опасная запись TAR: $entryName")
            }
            skipFully(input, padding(size))
        }
        if (count == 0) throw IOException("TAR не содержит записей")
        return Result(true, "Распаковано файлов: $count", destination.absolutePath)
    }

    private fun copyEntry(input: InputStream, output: File, expected: Long, previousTotal: Long): Long {
        if (expected > MAX_ENTRY_BYTES) throw IOException("Слишком большой файл в архиве")
        val parent = output.parentFile ?: throw IOException("Нет папки назначения")
        ensureDirectory(parent)
        val part = File.createTempFile(".root-entry-", ".part", parent)
        var copied = 0L
        try {
            FileOutputStream(part).use { fileOutput ->
                val buffer = ByteArray(BUFFER_SIZE)
                var remaining = expected
                while (remaining != 0L) {
                    val requested = if (remaining < 0L) buffer.size else minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, requested)
                    if (read < 0) break
                    if (read == 0) continue
                    copied += read
                    if (remaining > 0L) remaining -= read
                    if (copied > MAX_ENTRY_BYTES || previousTotal + copied > MAX_TOTAL_BYTES) {
                        throw IOException("Превышен лимит распаковки")
                    }
                    fileOutput.write(buffer, 0, read)
                }
                fileOutput.fd.sync()
            }
            if (expected >= 0 && copied != expected) throw IOException("Повреждённая запись архива")
            replaceAtomically(part.toPath(), output.toPath())
            return copied
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    private fun addToZip(
        source: File,
        entryName: String,
        destination: File,
        output: ZipOutputStream,
        usedNames: MutableSet<String>
    ): Int {
        if (source.canonicalFile == destination || hasSymbolicLinkInPath(source.toPath()) ||
            source.name.endsWith(".part", ignoreCase = true)) return 0
        if (Files.isDirectory(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            val dirName = entryName.trimEnd('/') + "/"
            var count = 1
            if (usedNames.add(dirName)) {
                output.putNextEntry(ZipEntry(dirName)).also { output.closeEntry() }
            }
            val children = source.listFiles() ?: throw IOException("Не удалось прочитать каталог: ${source.path}")
            children.filter { it.canonicalFile != destination && !it.name.endsWith(".part", ignoreCase = true) }.forEach { child ->
                val childName = uniqueName("${entryName.trimEnd('/')}/${child.name}", usedNames)
                count += addToZip(child, childName, destination, output, usedNames)
            }
            return count
        }
        if (!isRegularFileWithoutLinks(source)) return 0
        output.putNextEntry(ZipEntry(entryName))
        openWithoutFollowingLinks(source).use { input -> input.copyTo(output, BUFFER_SIZE) }
        output.closeEntry()
        return 1
    }

    private fun uniqueName(name: String, used: MutableSet<String>): String {
        if (used.add(name)) return name
        val base = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "").let { if (it.isBlank()) "" else ".${it}" }
        var index = 2
        while (!used.add("$base ($index)$extension")) index++
        return "$base ($index)$extension"
    }

    private fun prepareDestination(destination: File) {
        if (Files.isSymbolicLink(destination.toPath())) throw SecurityException("Папка назначения является символической ссылкой")
        if (!prepareParent(destination)) throw IOException("Не удалось создать папку назначения")
    }

    private fun prepareParent(directory: File): Boolean {
        val absolute = directory.toPath().toAbsolutePath().normalize()
        if (hasSymbolicLinkInPath(absolute)) return false
        val missing = ArrayDeque<Path>()
        var current: Path? = absolute
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            missing.addFirst(current)
            current = current.parent
        }
        if (current == null || Files.isSymbolicLink(current) ||
            !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) return false
        for (path in missing) {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
            } else {
                try {
                    Files.createDirectory(path)
                } catch (_: Exception) {
                    return false
                }
                if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
            }
        }
        return true
    }

    private fun ensureDirectory(directory: File) {
        if (!prepareParent(directory)) throw SecurityException("Недопустимая папка в архиве: ${directory.path}")
    }

    private fun safeOutput(root: File, name: String): File {
        val normalized = name.replace('\\', '/')
        if (normalized.startsWith('/') || normalized.startsWith("~/") || normalized.split('/').any { it == ".." }) {
            throw SecurityException("Недопустимый путь в архиве: $name")
        }
        if (normalized.contains(':')) throw SecurityException("Недопустимый путь в архиве: $name")
        val clean = normalized.split('/').filter { it.isNotBlank() && it != "." }.joinToString("/")
        if (clean.isBlank()) throw SecurityException("Пустой путь в архиве")
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val outputPath = rootPath.resolve(clean).normalize()
        if (outputPath != rootPath && !outputPath.startsWith(rootPath)) {
            throw SecurityException("Недопустимый путь в архиве: $name")
        }
        var current: Path? = outputPath.parent
        while (current != null && (current == rootPath || current.startsWith(rootPath))) {
            if (Files.isSymbolicLink(current)) throw SecurityException("Символическая ссылка в пути архива")
            if (current == rootPath) break
            current = current.parent
        }
        if (Files.isSymbolicLink(outputPath)) throw SecurityException("Символическая ссылка в пути архива")
        return outputPath.toFile()
    }

    private fun isRegularFileWithoutLinks(file: File): Boolean =
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !hasSymbolicLinkInPath(file.toPath())

    private fun openWithoutFollowingLinks(file: File): InputStream =
        if (hasSymbolicLinkInPath(file.toPath())) {
            throw SecurityException("Символическая ссылка в пути архива")
        } else {
            Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        }

    private fun hasSymbolicLinkInPath(path: Path): Boolean {
        var current: Path? = path.toAbsolutePath().normalize()
        while (current != null) {
            if (Files.isSymbolicLink(current)) return true
            current = current.parent
        }
        return false
    }

    private fun replaceAtomically(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun zipContainsSymlink(archive: File): Boolean {
        var containsSymlink = false
        RandomAccessFile(archive, "r").use { input ->
            val length = input.length()
            val tailLength = minOf(length, 65_557L).toInt()
            if (tailLength < 22) throw IOException("Повреждённый ZIP: нет заголовка каталога")
            val tail = ByteArray(tailLength)
            input.seek(length - tailLength)
            input.readFully(tail)

            var eocd = -1
            for (offset in tail.size - 22 downTo 0) {
                if (u32(tail, offset) == 0x06054b50L) {
                    val commentLength = u16(tail, offset + 20)
                    if (offset + 22 + commentLength == tail.size) {
                        eocd = offset
                        break
                    }
                }
            }
            if (eocd < 0) throw IOException("Повреждённый ZIP: каталог не найден")

            if (u16(tail, eocd + 4) != 0 || u16(tail, eocd + 6) != 0 ||
                u16(tail, eocd + 8) != u16(tail, eocd + 10)) {
                throw IOException("Многодисковые ZIP-архивы не поддерживаются")
            }
            val entries = u16(tail, eocd + 10)
            val centralOffset = u32(tail, eocd + 16)
            val centralSize = u32(tail, eocd + 12)
            val eocdPosition = length - tailLength + eocd
            if (entries == 0xFFFF || centralOffset == 0xFFFFFFFFL) {
                throw IOException("ZIP64 архивы пока не поддерживаются")
            }
            if (entries > MAX_ENTRIES) throw IOException("Превышен лимит записей ZIP")
            if (centralOffset < 0 || centralSize < entries.toLong() * 46L ||
                centralOffset + centralSize > eocdPosition) {
                throw IOException("Повреждённое смещение каталога ZIP")
            }
            val centralEnd = centralOffset + centralSize
            var position = centralOffset
            repeat(entries) {
                if (position + 46 > centralEnd) throw IOException("Повреждённая запись каталога ZIP")
                input.seek(position)
                val fixed = ByteArray(46)
                input.readFully(fixed)
                if (u32(fixed, 0) != 0x02014b50L) throw IOException("Повреждённый каталог ZIP")
                val creatorHost = u16(fixed, 4) ushr 8
                val nameLength = u16(fixed, 28)
                val extraLength = u16(fixed, 30)
                val commentLength = u16(fixed, 32)
                val externalAttributes = u32(fixed, 38)
                val nextPosition = position + 46L + nameLength + extraLength + commentLength
                if (nextPosition > centralEnd) throw IOException("Повреждённая запись каталога ZIP")
                val unixMode = externalAttributes ushr 16
                if (creatorHost == 3 && (unixMode and 0xF000L) == 0xA000L) containsSymlink = true
                position = nextPosition
            }
            if (position != centralEnd) throw IOException("Некорректный размер каталога ZIP")
        }
        return containsSymlink
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) throw IOException("Повреждённый архив")
            offset += count
        }
    }

    private fun skipFully(input: InputStream, length: Long) {
        var remaining = length
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) remaining -= skipped
            else if (input.read() < 0) throw IOException("Повреждённый архив")
            else remaining--
        }
    }

    private fun padding(size: Long): Long = (512 - (size % 512)) % 512

    private fun tarString(bytes: ByteArray, offset: Int, length: Int): String {
        val end = (offset until offset + length).firstOrNull { bytes[it].toInt() == 0 } ?: (offset + length)
        return bytes.copyOfRange(offset, end).toString(Charsets.UTF_8).trim()
    }

    private fun tarSize(bytes: ByteArray, offset: Int, length: Int): Long {
        val text = tarString(bytes, offset, length).trim { it <= ' ' || it == '\u0000' }
        return if (text.isBlank()) 0L else text.toLongOrNull(8) ?: throw IOException("Некорректный размер TAR")
    }

    private fun validateTarChecksum(header: ByteArray) {
        val expected = tarSize(header, 148, 8)
        var actual = 0L
        header.indices.forEach { index ->
            actual += if (index in 148..155) ' '.code else header[index].toInt() and 0xFF
        }
        if (expected != actual) throw IOException("Некорректная контрольная сумма TAR")
    }

    private fun String.removeSuffixIgnoreCase(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this
}
