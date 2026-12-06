package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Immutable local npm input; the archive hash is separate from the instruction document hash. */
class CliSkillPackage private constructor(
    val packageName: String,
    val entrypoint: String,
    val sha256: String,
    val proposedOfflineCommands: List<List<String>>,
    private val archive: ByteArray,
) {
    fun openArchive(): InputStream = object : InputStream() {
        // Do not expose ByteArrayInputStream.transferTo, which can hand its backing array to a sink.
        private val source = ByteArrayInputStream(archive)
        override fun read(): Int = source.read()
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = source.read(bytes, offset, length)
        override fun skip(count: Long): Long = source.skip(count)
        override fun available(): Int = source.available()
    }

    companion object {
        const val MAX_ARCHIVE_BYTES = 2 * 1024 * 1024

        internal fun parse(bytes: ByteArray): Pair<SkillArtifact, CliSkillPackage> {
            require(bytes.size in 1..MAX_ARCHIVE_BYTES) { "Invalid npm archive size" }
            val archive = bytes.copyOf()
            return try {
                val tar = readGzipTar(archive)
                val skill = SkillArtifact.fromDocument(tar.document)
                val manifest = Json.parseToJsonElement(tar.manifest) as? JsonObject
                    ?: throw IllegalArgumentException("package.json must be an object")
                val name = manifest.string("name")
                require(name != null && name.length <= 214 && npmName.matches(name)) { "Invalid npm package name" }
                require(semver.matches(skill.version) && manifest.string("version") == skill.version) {
                    "package.json version must match SKILL.md metadata.version"
                }
                requireOfflineMetadata(manifest)
                val entrypoint = manifest.entrypoint()
                require(tar.paths["package/$entrypoint"] == TarPath.FILE) { "Declared npm entrypoint is missing" }
                val digest = MessageDigest.getInstance("SHA-256").digest(archive).toHexString()
                skill to CliSkillPackage(name, entrypoint, digest, manifest.offlineCommands(), archive)
            } catch (e: IOException) {
                throw IllegalArgumentException("Invalid gzip/tar npm archive", e)
            }
        }
    }
}

private const val TAR_BLOCK = 512
private const val MAX_EXPANDED_BYTES = 8 * 1024 * 1024
private const val MAX_MEMBER_BYTES = 2 * 1024 * 1024
private const val MAX_METADATA_BYTES = 64 * 1024
private const val MAX_MEMBERS = 2_048

private val npmComponent = "[a-z0-9][a-z0-9._-]*"
private val npmName = Regex("(?:@$npmComponent/)?$npmComponent")
private val npmBinName = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
private const val VERSION_NUMBER = "(0|[1-9][0-9]*)"
private const val PRERELEASE_IDENTIFIER = "(0|[1-9][0-9]*|[0-9]*[A-Za-z-][A-Za-z0-9-]*)"
private val semver = Regex(
    "$VERSION_NUMBER\\.$VERSION_NUMBER\\.$VERSION_NUMBER(?:-$PRERELEASE_IDENTIFIER(?:\\.$PRERELEASE_IDENTIFIER)*)?" +
        "(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?",
)
private val dependencyFields = listOf("dependencies", "devDependencies", "optionalDependencies", "peerDependencies")

private fun JsonObject.string(key: String): String? = get(key)?.strictString()
private fun JsonElement.strictString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.offlineCommands(): List<List<String>> {
    // Existing npm archives may use this namespace for unrelated data. Unknown or invalid metadata grants nothing.
    val metadata = get("lumynoid") as? JsonObject ?: return emptyList()
    if (metadata.size != 1) return emptyList()
    val commands = metadata["offlineCommands"] as? JsonArray ?: return emptyList()
    if (commands.size > 16) return emptyList()
    val parsed = commands.map { command ->
        if (command !is JsonArray || FinancialCommand.isReserved(command) || isAccountCommand(command)) return emptyList()
        java.util.Collections.unmodifiableList(command.skillArguments() ?: return emptyList())
    }
    if (parsed.toSet().size != parsed.size) return emptyList()
    return java.util.Collections.unmodifiableList(parsed)
}

private fun requireOfflineMetadata(manifest: JsonObject) {
    // This offline lane supports vendored relative JS files, not npm dependency resolution.
    for (key in dependencyFields) {
        val value = manifest[key]
        require(value == null || value is JsonObject && value.isEmpty()) { "Unsupported npm $key" }
    }
    for (key in listOf("bundleDependencies", "bundledDependencies")) {
        val value = manifest[key]
        require(value == null || value == JsonPrimitive(false) || value is JsonArray && value.isEmpty()) {
            "Unsupported npm $key"
        }
    }
    require("workspaces" !in manifest && "overrides" !in manifest) { "Unsupported npm workspace or override" }
    require("gypfile" !in manifest || manifest["gypfile"] == JsonPrimitive(false)) { "Native addons are not supported" }
    if ("type" in manifest) {
        require(manifest.string("type") in listOf("commonjs", "module")) { "Invalid npm package type" }
    }
    // Valid lifecycle scripts may be present; the isolated installer disables them.
    manifest["scripts"]?.let { scripts ->
        require(scripts is JsonObject && scripts.values.all { it.strictString() != null }) { "Invalid npm scripts" }
    }
}

private fun JsonObject.entrypoint(): String {
    val declared = when (val bin = get("bin")) {
        null -> string("main")
        is JsonObject -> bin.entries.singleOrNull()
            ?.takeIf { npmBinName.matches(it.key) }
            ?.value?.strictString()
        else -> bin.strictString()
    }
    val entrypoint = requireNotNull(declared) { "Declare an npm bin or main entrypoint" }.removePrefix("./")
    val extension = entrypoint.substringAfterLast('.', "")
    require(extension == "js" || extension == "cjs" || extension == "mjs") {
        "The npm entrypoint must be a JavaScript file"
    }
    return entrypoint
}

private enum class TarPath { FILE, DIRECTORY, IMPLIED_DIRECTORY }

private data class TarContents(val document: String, val manifest: String, val paths: Map<String, TarPath>)

private class GzipMember(source: InputStream) : GZIPInputStream(source) {
    val deflatedBytes: Long get() = inf.bytesRead
}

private fun readGzipTar(archive: ByteArray): TarContents {
    val source = ByteArrayInputStream(archive)
    return GzipMember(source).use { gzip ->
        val headerBytes = archive.size - source.available()
        val contents = readTar(DataInputStream(gzip))
        // GZIPInputStream may otherwise ignore trailing garbage or read another member.
        require(headerBytes + gzip.deflatedBytes + 8 == archive.size.toLong()) { "Expected one gzip member" }
        contents
    }
}

private fun readTar(input: DataInputStream): TarContents {
    val header = ByteArray(TAR_BLOCK)
    val scratch = ByteArray(8 * 1024)
    val paths = mutableMapOf<String, TarPath>()
    var memberCount = 0
    var document: String? = null
    var manifest: String? = null
    var expanded = 0
    while (true) {
        input.readFully(header)
        expanded += TAR_BLOCK
        require(expanded <= MAX_EXPANDED_BYTES) { "Expanded npm archive is too large" }
        if (header.isZero()) break
        val checksum = header.indices.sumOf { if (it in 148..155) 32 else header[it].toInt() and 0xff }
        require(header.octal(148, 8) == checksum.toLong()) { "Invalid tar header checksum" }
        val prefix = when (header.decodeToString(257, 265)) {
            // npm's tar also recognizes a 130-byte prefix followed by optional timestamps.
            "ustar\u000000" -> header.text(345, if (header[475] == 0.toByte()) 130 else 155)
            "ustar  \u0000" -> "" // GNU's old header has no USTAR path prefix.
            else -> throw IllegalArgumentException("Unsupported tar header format")
        }
        val directory = when (header[156].toInt()) {
            0, '0'.code -> false
            '5'.code -> true
            else -> throw IllegalArgumentException("Only regular files and directories are allowed in npm archives")
        }
        require(header.isZero(157, 100) && header.octal(100, 8) <= 0x1ff) { "Invalid tar member metadata" }
        val name = header.text(0, 100)
        require(name.isNotEmpty()) { "Empty tar member name" }
        val rawPath = if (prefix.isEmpty()) name else "$prefix/$name"
        val path = if (directory) rawPath.removeSuffix("/") else rawPath
        val parts = path.split('/')
        require(parts.first() == "package" && (directory || parts.size > 1) && parts.all(::canonicalComponent)) {
            "Non-canonical npm archive path"
        }
        require(parts.none { it == "node_modules" || it.endsWith(".node", ignoreCase = true) || it == "binding.gyp" }) {
            "Bundled npm dependencies and native addons are not supported"
        }
        require(path != "package/npm-shrinkwrap.json" && path != "package/package-lock.json") {
            "npm lockfiles are not supported inside the package"
        }
        val previous = paths.put(path, if (directory) TarPath.DIRECTORY else TarPath.FILE)
        require(previous == null || directory && previous == TarPath.IMPLIED_DIRECTORY) {
            "Duplicate or conflicting npm archive members"
        }
        require(++memberCount <= MAX_MEMBERS) { "Too many npm archive members" }
        var ancestor = path
        while ('/' in ancestor) {
            ancestor = ancestor.substringBeforeLast('/')
            val parent = paths.putIfAbsent(ancestor, TarPath.IMPLIED_DIRECTORY)
            require(parent != TarPath.FILE) { "Conflicting npm archive directory" }
            if (parent != null) break
        }

        val size = header.octal(124, 12)
        require(size <= MAX_MEMBER_BYTES && (!directory || size == 0L)) { "Invalid npm archive member size" }
        val length = size.toInt()
        val padding = (TAR_BLOCK - length % TAR_BLOCK) % TAR_BLOCK
        expanded += length + padding
        require(expanded <= MAX_EXPANDED_BYTES) { "Expanded npm archive is too large" }
        when (path) {
            "package/SKILL.md" -> document = input.readMetadata(length, directory)
            "package/package.json" -> manifest = input.readMetadata(length, directory)
            else -> {
                var remaining = length
                while (remaining > 0) {
                    val count = minOf(remaining, scratch.size)
                    input.readFully(scratch, 0, count)
                    remaining -= count
                }
            }
        }
        input.readFully(scratch, 0, padding)
        require(scratch.isZero(0, padding)) { "Nonzero tar member padding" }
    }
    input.readFully(header)
    require(header.isZero()) { "Missing tar end marker" }
    expanded += TAR_BLOCK
    while (true) {
        val count = input.read(scratch)
        if (count < 0) break
        require(scratch.isZero(0, count)) { "Unexpected tar data after end marker" }
        expanded += count
        require(expanded <= MAX_EXPANDED_BYTES) { "Expanded npm archive is too large" }
    }
    require(expanded <= MAX_EXPANDED_BYTES && expanded % TAR_BLOCK == 0) { "Invalid tar padding" }
    return TarContents(
        requireNotNull(document) { "Missing package/SKILL.md" },
        requireNotNull(manifest) { "Missing package/package.json" },
        paths,
    )
}

private fun canonicalComponent(component: String): Boolean =
    component.isNotEmpty() && component != "." && component != ".." &&
        component.none { it == '\\' || it.isISOControl() }

private fun DataInputStream.readMetadata(size: Int, directory: Boolean): String {
    require(!directory && size in 1..MAX_METADATA_BYTES) { "Invalid npm metadata file" }
    return ByteArray(size).also { readFully(it) }.decodeToString(throwOnInvalidSequence = true)
}

private fun ByteArray.text(offset: Int, length: Int): String {
    val end = offset + length
    var stop = offset
    while (stop < end && this[stop] != 0.toByte()) stop++
    require(isZero(stop, end - stop)) { "Invalid tar path field" }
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
    require(cursor > first && (cursor until end).all { this[it] == 0.toByte() || this[it] == ' '.code.toByte() }) {
        "Invalid tar numeric field"
    }
    return number
}

private fun ByteArray.isZero(offset: Int = 0, length: Int = size): Boolean =
    (offset until offset + length).all { this[it] == 0.toByte() }
