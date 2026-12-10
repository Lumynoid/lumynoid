package dev.lusalhi.lumynoid.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater

/** The packaging an archive arrived in. npm archives also need a `package.json` with a valid name. */
enum class SkillArchiveFormat { ZIP, NPM }

internal class SkillArchive(val format: SkillArchiveFormat, val folder: SkillFolder)

/**
 * Reads a skill archive, picked by the user or downloaded from a link, into a checked [SkillFolder] (AD-21). The format is
 * chosen by magic bytes, never by file name: `PK` for zip and `.skill`, gzip for npm tarballs. Nothing in the archive is
 * executed. Every limit counts the bytes actually inflated; sizes declared in headers are only cross-checked.
 */
internal object SkillArchiveReader {
    fun read(bytes: ByteArray): SkillArchive {
        if (bytes.size > SkillFolder.MAX_ARCHIVE_BYTES) reject(SkillArchiveRejection.ARCHIVE_TOO_LARGE)
        if (bytes.size < 4) reject(SkillArchiveRejection.UNSUPPORTED_FORMAT)
        val gzip = bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        val zip = bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
            ((bytes[2] == 3.toByte() && bytes[3] == 4.toByte()) || (bytes[2] == 5.toByte() && bytes[3] == 6.toByte()))
        return when {
            gzip -> SkillArchive(SkillArchiveFormat.NPM, readGzipTar(bytes))
            zip -> SkillArchive(
                SkillArchiveFormat.ZIP,
                try {
                    readZip(bytes)
                } catch (_: CharacterCodingException) {
                    corrupt("A zip entry name is not UTF-8")
                },
            )
            else -> reject(SkillArchiveRejection.UNSUPPORTED_FORMAT)
        }
    }
}

private fun corrupt(detail: String): Nothing = reject(SkillArchiveRejection.CORRUPT_ARCHIVE, detail)

// --- gzip tar (npm)

private const val TAR_BLOCK = 512
private const val MAX_TAR_METADATA_BYTES = 64 * 1024

/** The whole tar stream, including headers, padding and dropped files, may inflate this far at most. */
private const val MAX_TAR_STREAM_BYTES = SkillFolder.MAX_FOLDER_BYTES + 4 * 1024 * 1024

private class GzipMember(source: InputStream) : GZIPInputStream(source) {
    val deflatedBytes: Long get() = inf.bytesRead
}

private fun readGzipTar(archive: ByteArray): SkillFolder = try {
    val source = ByteArrayInputStream(archive)
    GzipMember(source).use { gzip ->
        val headerBytes = archive.size - source.available()
        val folder = readTar(DataInputStream(gzip))
        // GZIPInputStream may otherwise ignore trailing garbage or read another member.
        if (headerBytes + gzip.deflatedBytes + 8 != archive.size.toLong()) corrupt("Expected one gzip member")
        folder
    }
} catch (_: IOException) {
    // Includes truncated data, bad gzip framing and undecodable names (CharacterCodingException).
    corrupt("Unreadable gzip/tar archive")
}

private fun readTar(input: DataInputStream): SkillFolder {
    val builder = SkillFolderBuilder()
    val header = ByteArray(TAR_BLOCK)
    val scratch = ByteArray(8 * 1024)
    var expanded = 0L
    var longPath: String? = null

    fun count(bytes: Long) {
        expanded += bytes
        if (expanded > MAX_TAR_STREAM_BYTES) reject(SkillArchiveRejection.FOLDER_TOO_LARGE)
    }

    fun skip(length: Long) {
        var remaining = length
        while (remaining > 0) {
            val chunk = minOf(remaining, scratch.size.toLong()).toInt()
            input.readFully(scratch, 0, chunk)
            remaining -= chunk
        }
    }

    while (true) {
        input.readFully(header)
        count(TAR_BLOCK.toLong())
        if (header.isZero()) break
        val checksum = header.indices.sumOf { if (it in 148..155) 32 else header[it].toInt() and 0xff }
        if (header.octal(148, 8) != checksum.toLong()) corrupt("Invalid tar header checksum")
        val prefix = when (header.decodeToString(257, 265)) {
            // npm's tar also recognizes a 130-byte prefix followed by optional timestamps.
            "ustar\u000000" -> header.text(345, if (header[475] == 0.toByte()) 130 else 155)
            "ustar  \u0000" -> "" // GNU's old header has no USTAR path prefix.
            else -> corrupt("Unsupported tar header format")
        }
        val size = header.octal(124, 12)
        if (size > MAX_TAR_STREAM_BYTES) reject(SkillArchiveRejection.FOLDER_TOO_LARGE)
        val padding = (TAR_BLOCK - size % TAR_BLOCK) % TAR_BLOCK
        count(size + padding)
        val type = header[156].toInt().toChar()
        val name = header.text(0, 100)
        val headerPath = if (prefix.isEmpty()) name else "$prefix/$name"
        when (type) {
            // A pax extended header or a GNU long name carries the next entry's path.
            'x', 'L' -> {
                if (size > MAX_TAR_METADATA_BYTES) corrupt("Oversized tar metadata")
                val data = ByteArray(size.toInt()).also { input.readFully(it) }
                longPath = if (type == 'L') data.decodeToString(throwOnInvalidSequence = true).trimEnd('\u0000')
                    else paxPath(data) ?: longPath
            }
            'g' -> skip(size)
            '0', '\u0000', '5' -> {
                val directory = type == '5'
                val path = longPath ?: headerPath
                longPath = null
                if (path.isEmpty()) corrupt("Empty tar member name")
                val accepted = builder.accept(path, directory)
                if (directory) {
                    if (size != 0L) corrupt("A tar folder has contents")
                    if (accepted != null) builder.addDirectory(accepted)
                } else if (accepted == null) {
                    skip(size)
                } else {
                    if (size > builder.nextFileLimit) reject(builder.overLimitReason, accepted)
                    val data = ByteArray(size.toInt()).also { input.readFully(it) }
                    val executable = header.octal(100, 8) and 0b001_001_001 != 0L
                    builder.addFile(accepted, data, executable)
                }
            }
            else -> reject(SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY, headerPath)
        }
        input.readFully(scratch, 0, padding.toInt())
        if (!scratch.isZero(0, padding.toInt())) corrupt("Nonzero tar member padding")
    }
    if (longPath != null) corrupt("A tar path header has no entry")
    input.readFully(header)
    if (!header.isZero()) corrupt("Missing tar end marker")
    count(TAR_BLOCK.toLong())
    while (true) {
        val read = input.read(scratch)
        if (read < 0) break
        if (!scratch.isZero(0, read)) corrupt("Unexpected tar data after end marker")
        count(read.toLong())
    }
    if (expanded % TAR_BLOCK != 0L) corrupt("Invalid tar padding")
    return builder.build()
}

/** The `path` record of a pax extended header, if any. Records are `<length> <key>=<value>\n`. */
private fun paxPath(data: ByteArray): String? {
    var offset = 0
    var path: String? = null
    while (offset < data.size) {
        var cursor = offset
        var length = 0
        while (cursor < data.size && data[cursor] in '0'.code.toByte()..'9'.code.toByte()) {
            length = length * 10 + (data[cursor] - '0'.code.toByte())
            if (length > data.size) corrupt("Invalid pax record")
            cursor++
        }
        if (cursor == offset || cursor >= data.size || data[cursor] != ' '.code.toByte()) corrupt("Invalid pax record")
        val end = offset + length
        if (length == 0 || end > data.size || data[end - 1] != '\n'.code.toByte()) corrupt("Invalid pax record")
        val record = data.decodeToString(cursor + 1, end - 1, throwOnInvalidSequence = true)
        val key = record.substringBefore('=', "")
        if (key == "path") path = record.substringAfter('=')
        offset = end
    }
    return path
}

private fun ByteArray.text(offset: Int, length: Int): String {
    val end = offset + length
    var stop = offset
    while (stop < end && this[stop] != 0.toByte()) stop++
    if (!isZero(stop, end - stop)) corrupt("Invalid tar path field")
    return decodeToString(offset, stop, throwOnInvalidSequence = true)
}

private fun ByteArray.octal(offset: Int, length: Int): Long {
    val end = offset + length
    var cursor = offset
    while (cursor < end && this[cursor] == ' '.code.toByte()) cursor++
    val first = cursor
    var number = 0L
    while (cursor < end && this[cursor] in '0'.code.toByte()..'7'.code.toByte()) {
        number = number * 8 + this[cursor++] - '0'.code
    }
    if (cursor == first || !(cursor until end).all { this[it] == 0.toByte() || this[it] == ' '.code.toByte() }) {
        corrupt("Invalid tar numeric field")
    }
    return number
}

private fun ByteArray.isZero(offset: Int = 0, length: Int = size): Boolean =
    (offset until offset + length).all { this[it] == 0.toByte() }

// --- zip and .skill

private const val EOCD_SIGNATURE = 0x06054b50L
private const val CENTRAL_SIGNATURE = 0x02014b50L
private const val LOCAL_SIGNATURE = 0x04034b50L
private const val UNIX_HOST = 3
private const val TYPE_MASK = 0xF000 // octal 170000
private const val TYPE_FILE = 0x8000 // octal 100000
private const val TYPE_DIRECTORY = 0x4000 // octal 040000

private fun readZip(archive: ByteArray): SkillFolder {
    val eocd = findEndOfCentralDirectory(archive) ?: corrupt("No zip end record")
    val entries = archive.u16(eocd + 10)
    val directorySize = archive.u32(eocd + 12)
    val directoryOffset = archive.u32(eocd + 16)
    if (eocd + 22 + archive.u16(eocd + 20) != archive.size) corrupt("Trailing data after the zip end record")
    if (archive.u16(eocd + 4) != 0 || archive.u16(eocd + 6) != 0 || archive.u16(eocd + 8) != entries) {
        corrupt("Multi-part zip archives are not supported")
    }
    if (entries == 0xFFFF || directorySize == 0xFFFFFFFFL || directoryOffset == 0xFFFFFFFFL) corrupt("zip64 is not supported")
    val directoryEnd = directoryOffset + directorySize
    if (directoryEnd > eocd) corrupt("Central directory out of range")
    val builder = SkillFolderBuilder()
    var cursor = directoryOffset
    repeat(entries) {
        if (cursor + 46 > directoryEnd || archive.u32(cursor.toInt()) != CENTRAL_SIGNATURE) corrupt("Bad central directory entry")
        val at = cursor.toInt()
        val madeBy = archive.u16(at + 4)
        val flags = archive.u16(at + 8)
        val method = archive.u16(at + 10)
        val crc = archive.u32(at + 16)
        val compressedSize = archive.u32(at + 20)
        val size = archive.u32(at + 24)
        val nameLength = archive.u16(at + 28)
        val next = cursor + 46 + nameLength + archive.u16(at + 30) + archive.u16(at + 32)
        if (next > directoryEnd) corrupt("Central directory entry out of range")
        if (flags and 0x41 != 0) corrupt("Encrypted zip entries are not supported")
        if (archive.u16(at + 34) != 0) corrupt("Multi-part zip archives are not supported")
        val localOffset = archive.u32(at + 42)
        if (compressedSize == 0xFFFFFFFFL || size == 0xFFFFFFFFL || localOffset == 0xFFFFFFFFL) corrupt("zip64 is not supported")
        val name = archive.decodeToString(at + 46, at + 46 + nameLength, throwOnInvalidSequence = true)
        val mode = if (madeBy ushr 8 == UNIX_HOST) (archive.u32(at + 38) ushr 16).toInt() else 0
        val directory = when (mode and TYPE_MASK) {
            TYPE_DIRECTORY -> true
            TYPE_FILE -> if (name.endsWith("/")) corrupt("A file entry ends with /") else false
            0 -> name.endsWith("/") // No Unix type: the trailing slash decides.
            else -> reject(SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY, name)
        }
        val path = builder.accept(name, directory)
        if (path != null && directory) {
            if (size != 0L) corrupt("A zip folder has contents")
            builder.addDirectory(path)
        } else if (path != null) {
            val data = entryData(archive, localOffset, at + 46, nameLength, compressedSize, directoryOffset)
            if (size > builder.nextFileLimit) reject(builder.overLimitReason, path)
            val bytes = when (method) {
                0 -> if (compressedSize != size) corrupt("Stored size mismatch") else archive.copyOfRange(data, data + size.toInt())
                8 -> inflate(archive, data, compressedSize.toInt(), builder)
                else -> corrupt("Unsupported zip compression method $method")
            }
            if (bytes.size.toLong() != size) corrupt("Inflated size differs from the central directory")
            if (CRC32().apply { update(bytes) }.value != crc) corrupt("CRC mismatch")
            builder.addFile(path, bytes, mode and 0b001_001_001 != 0)
        }
        cursor = next
    }
    if (cursor != directoryEnd) corrupt("Central directory size mismatch")
    return builder.build()
}

/** Offset of the file data, after checking the local header against the central entry. */
private fun entryData(
    archive: ByteArray,
    localOffset: Long,
    centralName: Int,
    nameLength: Int,
    compressedSize: Long,
    directoryOffset: Long,
): Int {
    if (localOffset + 30 > directoryOffset || archive.u32(localOffset.toInt()) != LOCAL_SIGNATURE) corrupt("Bad local header")
    val local = localOffset.toInt()
    if (archive.u16(local + 26) != nameLength) corrupt("Local name differs from the central directory")
    val dataStart = localOffset + 30 + nameLength + archive.u16(local + 28)
    if (dataStart + compressedSize > directoryOffset) corrupt("Entry data out of range")
    for (index in 0 until nameLength) {
        if (archive[local + 30 + index] != archive[centralName + index]) corrupt("Local name differs from the central directory")
    }
    return dataStart.toInt()
}

private fun inflate(archive: ByteArray, offset: Int, length: Int, builder: SkillFolderBuilder): ByteArray {
    val limit = builder.nextFileLimit
    val inflater = Inflater(true)
    try {
        inflater.setInput(archive, offset, length)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var padded = false
        while (!inflater.finished()) {
            val count = inflater.inflate(buffer)
            if (count == 0) {
                if (inflater.needsDictionary()) corrupt("Deflate stream needs a dictionary")
                // Raw inflate may need one dummy byte past the input to finish.
                if (!inflater.needsInput() || padded) corrupt("Truncated deflate stream")
                inflater.setInput(byteArrayOf(0))
                padded = true
                continue
            }
            output.write(buffer, 0, count)
            if (output.size() > limit) reject(builder.overLimitReason)
        }
        return output.toByteArray()
    } catch (_: DataFormatException) {
        corrupt("Invalid deflate data")
    } finally {
        inflater.end()
    }
}

private fun findEndOfCentralDirectory(archive: ByteArray): Int? {
    var at = archive.size - 22
    val lowest = maxOf(0, archive.size - 22 - 0xFFFF)
    while (at >= lowest) {
        if (archive.u32(at) == EOCD_SIGNATURE) return at
        at--
    }
    return null
}

private fun ByteArray.u16(at: Int): Int {
    if (at < 0 || at + 2 > size) corrupt("Truncated zip structure")
    return (this[at].toInt() and 0xff) or ((this[at + 1].toInt() and 0xff) shl 8)
}

private fun ByteArray.u32(at: Int): Long {
    if (at < 0 || at + 4 > size) corrupt("Truncated zip structure")
    return u16(at).toLong() or (u16(at + 2).toLong() shl 16)
}

private fun ByteArray.u32(at: Long): Long = if (at > Int.MAX_VALUE) corrupt("Truncated zip structure") else u32(at.toInt())
