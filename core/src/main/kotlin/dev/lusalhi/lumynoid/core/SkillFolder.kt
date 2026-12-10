package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest

/** Why an archive or folder cannot become an installed skill. The app shows a fixed sentence for each (AD-21). */
enum class SkillArchiveRejection {
    /** Not a zip, `.skill` or npm (gzip tar) archive. */
    UNSUPPORTED_FORMAT,

    /** Damaged, inconsistent, encrypted, zip64 or multi-part archive. */
    CORRUPT_ARCHIVE,
    ARCHIVE_TOO_LARGE,
    FOLDER_TOO_LARGE,
    TOO_MANY_FILES,
    FILE_TOO_LARGE,
    PATH_TOO_LONG,

    /** An absolute path, `..`, `.`, an empty segment, a backslash or a control character. */
    UNSAFE_PATH,

    /** The same path twice, or a path that is both a file and a folder. */
    DUPLICATE_PATH,

    /** A symbolic or hard link, device, FIFO or any other entry that is not a plain file or folder. */
    LINK_OR_SPECIAL_ENTRY,
    MISSING_SKILL_MD,
    INVALID_SKILL_MD,
    INVALID_PACKAGE_JSON,

    // Download rejections (6.14): no plan is made.

    /** The GitHub repository does not exist or is not public. */
    REPOSITORY_NOT_FOUND,

    /** The GitHub link names a branch, tag or folder the repository does not have. */
    FOLDER_NOT_FOUND,

    /** No folder of the repository holds the skills.sh candidate's skill. */
    SKILL_NOT_FOUND,

    /** GitHub cut the repository's file list short, so the folder cannot be read whole. */
    TREE_TRUNCATED,

    /** GitHub's hourly limit for requests without an account is used up. */
    RATE_LIMITED,

    /** The server answered with an error or the connection failed. */
    DOWNLOAD_FAILED,

    /** A redirect left the source's hosts, or there were too many. */
    REDIRECT_REJECTED,

    // Claude marketplace rejections (6.15): no list and no plan.

    /** The repository has no `.claude-plugin/marketplace.json`. */
    MARKETPLACE_NOT_FOUND,

    /** `marketplace.json` does not parse, is too large, or has no `plugins` array. */
    MARKETPLACE_INVALID,

    /** The marketplace lists no plugin with that name. */
    PLUGIN_NOT_FOUND,
}

/** A typed rejection raised before any install card exists (AD-21). */
class SkillArchiveRejected(val reason: SkillArchiveRejection, detail: String? = null) :
    IllegalArgumentException(detail?.let { "${reason.name}: $it" } ?: reason.name)

internal fun reject(reason: SkillArchiveRejection, detail: String? = null): Nothing =
    throw SkillArchiveRejected(reason, detail)

/** One regular file of a skill folder: its canonical path, raw bytes and executable bit. */
class SkillFile private constructor(val path: String, private val bytes: ByteArray, val executable: Boolean) {
    val size: Long get() = bytes.size.toLong()
    val sha256: String = SkillManifest.sha256(bytes)

    /** A read-only stream that never exposes the backing array. */
    fun open(): InputStream = object : InputStream() {
        private val source = ByteArrayInputStream(bytes)
        override fun read(): Int = source.read()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = source.read(buffer, offset, length)
        override fun skip(count: Long): Long = source.skip(count)
        override fun available(): Int = source.available()
    }

    internal fun entry() = SkillManifestEntry(path, size, sha256, executable)

    companion object {
        fun of(path: String, bytes: ByteArray, executable: Boolean = false): SkillFile =
            SkillFile(path, bytes.copyOf(), executable)

        internal fun adopt(path: String, bytes: ByteArray, executable: Boolean): SkillFile = SkillFile(path, bytes, executable)
    }
}

data class SkillManifestEntry(val path: String, val size: Long, val sha256: String, val executable: Boolean)

/**
 * The canonical manifest of a skill folder (AD-21): every file's relative path, size, SHA-256 of its raw bytes and executable
 * bit, sorted by the UTF-8 bytes of the path. It serializes to compact JSON
 * `{"format":1,"files":[{"path":"…","size":N,"sha256":"…","executable":false},…]}` with only `"` and `\` escaped (paths
 * hold no control characters), and the revision digest is the SHA-256 of those bytes. Every source must produce exactly
 * this form; `manifest.json` in the stored folder holds the same bytes.
 */
class SkillManifest private constructor(val entries: List<SkillManifestEntry>) {
    private val byPath = entries.associateBy { it.path }
    private val bytes: ByteArray = serialize(entries)

    val digest: String = sha256(bytes)
    val totalBytes: Long get() = entries.sumOf { it.size }

    fun serialized(): ByteArray = bytes.copyOf()

    fun entry(path: String): SkillManifestEntry? = byPath[path]

    companion object {
        const val FORMAT = 1

        /** Sorts and checks [entries]; paths must already be canonical and unique. */
        fun of(entries: List<SkillManifestEntry>): SkillManifest {
            val sorted = entries.sortedWith { a, b -> compareUtf8(a.path, b.path) }
            for (index in sorted.indices) {
                val entry = sorted[index]
                require(isCanonicalPath(entry.path)) { "Non-canonical manifest path" }
                require(entry.size >= 0 && isDigest(entry.sha256)) { "Invalid manifest entry" }
                require(index == 0 || sorted[index - 1].path != entry.path) { "Duplicate manifest path" }
            }
            return SkillManifest(sorted)
        }

        /** Reads a stored manifest; null unless [bytes] is exactly the canonical serialization of what it lists. */
        fun parse(bytes: ByteArray): SkillManifest? = try {
            val root = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
                as? JsonObject ?: return null
            val format = (root["format"] as? JsonPrimitive)?.content
            if (format != FORMAT.toString() || root.keys != setOf("format", "files")) return null
            val files = root["files"] as? JsonArray ?: return null
            val entries = files.map { element ->
                val file = element as? JsonObject ?: return null
                fun field(key: String) = (file[key] as? JsonPrimitive)
                SkillManifestEntry(
                    field("path")?.takeIf { it.isString }?.content ?: return null,
                    field("size")?.takeIf { !it.isString }?.content?.toLongOrNull() ?: return null,
                    field("sha256")?.takeIf { it.isString }?.content ?: return null,
                    when (field("executable")?.takeIf { !it.isString }?.content) {
                        "true" -> true
                        "false" -> false
                        else -> return null
                    },
                )
            }
            of(entries).takeIf { it.bytes.contentEquals(bytes) }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }

        /** A relative `/` path of non-empty segments without `.`, `..`, backslashes or control characters. */
        fun isCanonicalPath(path: String): Boolean =
            path.isNotEmpty() && path.length <= SkillFolder.MAX_PATH_CHARS &&
                path.split('/').all { isCanonicalSegment(it) && !isSegmentTooLong(it) }

        private val sha256Pattern = Regex("[0-9a-f]{64}")

        /** True for a lowercase hex SHA-256: the form of a revision digest and of a manifest entry's hash. */
        fun isDigest(value: String): Boolean = sha256Pattern.matches(value)

        /** The lowercase hex SHA-256 of [bytes], as used for file hashes and the revision digest. */
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

        private fun serialize(entries: List<SkillManifestEntry>): ByteArray = buildString {
            append("{\"format\":").append(FORMAT).append(",\"files\":[")
            entries.forEachIndexed { index, entry ->
                if (index > 0) append(',')
                append("{\"path\":\"")
                for (char in entry.path) {
                    if (char == '"' || char == '\\') append('\\')
                    append(char)
                }
                append("\",\"size\":").append(entry.size)
                append(",\"sha256\":\"").append(entry.sha256)
                append("\",\"executable\":").append(entry.executable)
                append('}')
            }
            append("]}")
        }.encodeToByteArray()

        private fun compareUtf8(a: String, b: String): Int {
            val left = a.encodeToByteArray()
            val right = b.encodeToByteArray()
            for (index in 0 until minOf(left.size, right.size)) {
                val difference = (left[index].toInt() and 0xff) - (right[index].toInt() and 0xff)
                if (difference != 0) return difference
            }
            return left.size - right.size
        }
    }
}

/** A whole, checked Agent Skills folder whose root holds `SKILL.md`. */
class SkillFolder private constructor(val files: List<SkillFile>, val manifest: SkillManifest) {
    private val byPath = files.associateBy { it.path }

    val digest: String get() = manifest.digest

    fun file(path: String): SkillFile? = byPath[path]

    companion object {
        const val MAX_ARCHIVE_BYTES = 8 * 1024 * 1024
        const val MAX_FOLDER_BYTES = 16L * 1024 * 1024
        const val MAX_FILES = 1_000
        const val MAX_FILE_BYTES = 8 * 1024 * 1024
        const val MAX_PATH_CHARS = 255

        /** Android filesystems cap one file or folder name at 255 bytes, so a multibyte name can fit [MAX_PATH_CHARS] and fail. */
        const val MAX_SEGMENT_BYTES = 255

        /** A folder from canonical files, checked against the same limits as an archive. */
        fun of(files: List<SkillFile>): SkillFolder {
            if (files.size > MAX_FILES) reject(SkillArchiveRejection.TOO_MANY_FILES)
            var total = 0L
            val paths = HashSet<String>()
            for (file in files) {
                if (file.path.length > MAX_PATH_CHARS || file.path.split('/').any(::isSegmentTooLong)) {
                    reject(SkillArchiveRejection.PATH_TOO_LONG)
                }
                if (!SkillManifest.isCanonicalPath(file.path)) reject(SkillArchiveRejection.UNSAFE_PATH)
                if (file.size > MAX_FILE_BYTES) reject(SkillArchiveRejection.FILE_TOO_LARGE)
                total += file.size
                if (total > MAX_FOLDER_BYTES) reject(SkillArchiveRejection.FOLDER_TOO_LARGE)
                if (!paths.add(file.path)) reject(SkillArchiveRejection.DUPLICATE_PATH)
            }
            for (path in paths) {
                var ancestor = path
                while ('/' in ancestor) {
                    ancestor = ancestor.substringBeforeLast('/')
                    if (ancestor in paths) reject(SkillArchiveRejection.DUPLICATE_PATH)
                }
            }
            if (SKILL_DOCUMENT !in paths) reject(SkillArchiveRejection.MISSING_SKILL_MD)
            return SkillFolder(files.toList(), SkillManifest.of(files.map { it.entry() }))
        }

        const val SKILL_DOCUMENT = "SKILL.md"
    }
}

private fun isSegmentTooLong(segment: String): Boolean = segment.encodeToByteArray().size > SkillFolder.MAX_SEGMENT_BYTES

private fun isCanonicalSegment(segment: String): Boolean =
    segment.isNotEmpty() && segment != "." && segment != ".." &&
        segment.none { it == '\\' || it.isISOControl() || it == ' ' || it == ' ' }

/**
 * Collects archive entries or a downloaded file list into a [SkillFolder] (AD-21): unsafe paths and duplicates are rejected,
 * caches and OS clutter are dropped, the folder root is the one that holds `SKILL.md` (a single top folder is removed when
 * `SKILL.md` is not at the root), and bytes count against the [SkillFolder] limits as they are added. Call [accept] for every
 * entry first and add only the paths it returns.
 */
class SkillFolderBuilder {
    private val files = LinkedHashMap<String, Pair<ByteArray, Boolean>>()
    private val directories = HashSet<String>()
    private var entries = 0
    private var totalBytes = 0L

    /** The most bytes the next file may inflate to before a limit is exceeded. */
    val nextFileLimit: Int get() = minOf(SkillFolder.MAX_FILE_BYTES.toLong(), SkillFolder.MAX_FOLDER_BYTES - totalBytes).toInt()

    /** The reason a file that inflated past [nextFileLimit] is rejected. */
    val overLimitReason: SkillArchiveRejection
        get() = if (nextFileLimit < SkillFolder.MAX_FILE_BYTES) SkillArchiveRejection.FOLDER_TOO_LARGE
        else SkillArchiveRejection.FILE_TOO_LARGE

    /** The normalized path of an entry, or null when it is dropped. Rejects unsafe paths. */
    fun accept(rawPath: String, directory: Boolean): String? {
        if (++entries > MAX_ENTRIES) reject(SkillArchiveRejection.TOO_MANY_FILES)
        if (rawPath.length > MAX_RAW_PATH_CHARS) reject(SkillArchiveRejection.PATH_TOO_LONG)
        if (rawPath.startsWith("/")) reject(SkillArchiveRejection.UNSAFE_PATH, rawPath)
        val trimmed = if (directory) rawPath.removeSuffix("/") else rawPath
        if (trimmed.isEmpty()) reject(SkillArchiveRejection.UNSAFE_PATH, rawPath)
        val segments = trimmed.split('/')
        if (!segments.all(::isCanonicalSegment)) reject(SkillArchiveRejection.UNSAFE_PATH, rawPath)
        val dropped = segments.dropLast(1).any { it in DROPPED_FOLDERS } ||
            segments.last() in DROPPED_FOLDERS ||
            (!directory && (segments.last() == ".DS_Store" || segments.last().endsWith(".pyc")))
        return if (dropped) null else trimmed
    }

    fun addDirectory(path: String) {
        if (path in files) reject(SkillArchiveRejection.DUPLICATE_PATH, path)
        directories += path
    }

    fun addFile(path: String, bytes: ByteArray, executable: Boolean) {
        if (path in files || path in directories) reject(SkillArchiveRejection.DUPLICATE_PATH, path)
        if (bytes.size > SkillFolder.MAX_FILE_BYTES) reject(SkillArchiveRejection.FILE_TOO_LARGE, path)
        totalBytes += bytes.size
        if (totalBytes > SkillFolder.MAX_FOLDER_BYTES) reject(SkillArchiveRejection.FOLDER_TOO_LARGE)
        files[path] = bytes to executable
        if (files.size > SkillFolder.MAX_FILES) reject(SkillArchiveRejection.TOO_MANY_FILES)
    }

    fun build(): SkillFolder {
        val prefix = when {
            SkillFolder.SKILL_DOCUMENT in files -> ""
            else -> {
                val tops = (files.keys + directories).mapTo(HashSet()) { it.substringBefore('/') }
                val top = tops.singleOrNull()
                if (top != null && "$top/${SkillFolder.SKILL_DOCUMENT}" in files) "$top/"
                else reject(SkillArchiveRejection.MISSING_SKILL_MD)
            }
        }
        return SkillFolder.of(files.map { (path, value) -> SkillFile.adopt(path.removePrefix(prefix), value.first, value.second) })
    }

    private companion object {
        val DROPPED_FOLDERS = setOf("__pycache__", "node_modules", "__MACOSX")
        const val MAX_ENTRIES = 4_096
        const val MAX_RAW_PATH_CHARS = 1_024
    }
}
