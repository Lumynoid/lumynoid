package dev.lusalhi.lumynoid.core

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

/** Test helpers for skill folders and the archives they come in. */
internal object SkillFixtures {
    /** The canonical digest of the Task 0 fixture folder, the same in fixture.zip, fixture.skill and fixture.tgz. */
    const val FIXTURE_DIGEST = "97e52c88dfa8bee5963a3237cc46bfcc0822f7a63264b9859f67edb77e76f606"
    const val FIXTURE_CHANGED_DIGEST = "a2295f74a52f954e6a84e1f877bdad9a782286744182ee916e5a7188956aaf9d"

    fun resource(name: String): ByteArray =
        checkNotNull(SkillFixtures::class.java.getResourceAsStream("/skill-folder/$name")) { name }.use { it.readBytes() }

    fun document(id: String, description: String? = "Sample skill.", version: String? = "2.0", body: String = "Full instruction body.\n") =
        buildString {
            append("---\nname: ").append(id).append('\n')
            description?.let { append("description: ").append(it).append('\n') }
            version?.let { append("metadata:\n  version: ").append(it).append('\n') }
            append("---\n").append(body)
        }

    /** A folder artifact from in-memory files; `SKILL.md` comes from [document]. */
    fun artifact(
        id: String = "sample",
        description: String? = "Sample skill.",
        version: String? = "2.0",
        body: String = "sample marker\nFull instruction body.\n",
        files: Map<String, String> = emptyMap(),
    ): SkillArtifact = SkillArtifact.fromFolder(
        SkillFolder.of(
            listOf(SkillFile.of(SkillFolder.SKILL_DOCUMENT, document(id, description, version, body).encodeToByteArray())) +
                files.map { (path, text) -> SkillFile.of(path, text.encodeToByteArray(), path.endsWith(".py")) },
        ),
    )

    class ZipEntry(
        val name: String,
        val data: ByteArray = byteArrayOf(),
        /** Unix mode with type bits, written as the high half of the external attributes; null writes no Unix mode. */
        val mode: Int? = 0x81A4, // 0100644
        val deflate: Boolean = true,
        /** Overrides the uncompressed size the central directory declares. */
        val declaredSize: Long? = null,
        val flags: Int = 0x800,
    )

    /** A zip written byte by byte, so tests can produce entries `ZipOutputStream` refuses or cannot describe. */
    fun zip(entries: List<ZipEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        for (entry in entries) {
            val name = entry.name.encodeToByteArray()
            val payload = if (entry.deflate) deflate(entry.data) else entry.data
            val crc = CRC32().apply { update(entry.data) }.value
            val size = entry.declaredSize ?: entry.data.size.toLong()
            val offset = out.size()
            out.le32(0x04034b50).le16(20).le16(entry.flags).le16(if (entry.deflate) 8 else 0).le16(0).le16(0x21)
                .le32(crc).le32(payload.size.toLong()).le32(size).le16(name.size).le16(0)
            out.write(name)
            out.write(payload)
            central.le32(0x02014b50).le16(if (entry.mode != null) (3 shl 8) or 20 else 20).le16(20).le16(entry.flags)
                .le16(if (entry.deflate) 8 else 0).le16(0).le16(0x21).le32(crc).le32(payload.size.toLong()).le32(size)
                .le16(name.size).le16(0).le16(0).le16(0).le16(0).le32((entry.mode?.toLong() ?: 0L) shl 16).le32(offset.toLong())
            central.write(name)
        }
        val directoryOffset = out.size()
        out.write(central.toByteArray())
        out.le32(0x06054b50).le16(0).le16(0).le16(entries.size).le16(entries.size).le32(central.size().toLong())
            .le32(directoryOffset.toLong()).le16(0)
        return out.toByteArray()
    }

    fun zipOf(vararg files: Pair<String, String>): ByteArray = zip(files.map { (name, text) -> ZipEntry(name, text.encodeToByteArray()) })

    class TarEntry(val path: String, val data: ByteArray = byteArrayOf(), val type: Char = '0', val mode: String = "0000644", val link: String = "")

    fun tgz(entries: List<TarEntry>): ByteArray {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { output ->
            for (entry in entries) {
                val header = ByteArray(512)
                fun field(offset: Int, value: String) { value.encodeToByteArray().copyInto(header, offset) }
                field(0, entry.path)
                field(100, entry.mode)
                field(108, "0000000")
                field(116, "0000000")
                field(124, entry.data.size.toString(8).padStart(11, '0'))
                field(136, "00000000000")
                field(148, "        ")
                field(156, entry.type.toString())
                field(157, entry.link)
                field(257, "ustar\u000000")
                field(148, header.sumOf { it.toInt() and 0xff }.toString(8).padStart(6, '0') + "\u0000 ")
                output.write(header)
                output.write(entry.data)
                output.write(ByteArray((512 - entry.data.size % 512) % 512))
            }
            output.write(ByteArray(1024))
        }
        return bytes.toByteArray()
    }

    fun npm(vararg files: Pair<String, String>, name: String = "@tools/sample"): ByteArray = tgz(
        listOf(TarEntry("package/package.json", """{"name":"$name","version":"1.0.0"}""".encodeToByteArray())) +
            files.map { (path, text) -> TarEntry("package/$path", text.encodeToByteArray()) },
    )

    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        deflater.end()
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.le16(value: Int) = apply { write(value and 0xff); write(value ushr 8 and 0xff) }
    private fun ByteArrayOutputStream.le32(value: Int) = le32(value.toLong() and 0xffffffffL)
    private fun ByteArrayOutputStream.le32(value: Long) = apply { le16((value and 0xffff).toInt()); le16((value ushr 16 and 0xffff).toInt()) }
}
