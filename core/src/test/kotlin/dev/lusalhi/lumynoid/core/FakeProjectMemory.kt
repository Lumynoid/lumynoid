package dev.lusalhi.lumynoid.core

import java.io.IOException

/** The notes of projects in memory, with the checks of the real port and switches for the failures a phone can have. */
internal class FakeProjectMemory : ProjectMemoryPort {
    private val files = HashMap<Pair<String, MemoryFile>, MemoryFileState>()
    var failReads = false
    var unavailable = false
    var reads = 0
    val writes = mutableListOf<List<Any?>>()

    /** Runs inside every write before it checks anything, as a program on the phone changing the file would. */
    var beforeWrite: () -> Unit = {}

    fun put(project: String, file: MemoryFile, text: String) {
        val bytes = text.encodeToByteArray()
        files[project to file] = MemoryFileState.Present(text, bytes.size.toLong(), memorySha256(text))
    }

    fun set(project: String, file: MemoryFile, state: MemoryFileState) {
        if (state == MemoryFileState.Absent) files.remove(project to file) else files[project to file] = state
    }

    fun state(project: String, file: MemoryFile): MemoryFileState = files[project to file] ?: MemoryFileState.Absent

    fun text(project: String, file: MemoryFile): String? = (state(project, file) as? MemoryFileState.Present)?.text

    override suspend fun read(projectId: String): ProjectMemory? {
        reads++
        if (failReads) throw IOException("read failed")
        if (unavailable) return null
        return ProjectMemory(state(projectId, MemoryFile.MEMORY), state(projectId, MemoryFile.PROGRESS))
    }

    override suspend fun write(projectId: String, file: MemoryFile, content: String?, expectedSha256: String?): MemoryWrite {
        writes += listOf(projectId, file, content, expectedSha256)
        beforeWrite()
        if (unavailable) return MemoryWrite.Refused(MemoryRefusal.PROJECT_UNAVAILABLE)
        if (content != null && content.encodeToByteArray().size > ProjectMemoryLimits.NOTE_BYTES) {
            return MemoryWrite.Refused(MemoryRefusal.CONTENT_TOO_BIG)
        }
        val current = state(projectId, file)
        when (current) {
            is MemoryFileState.Unusable -> return MemoryWrite.Refused(current.reason)
            is MemoryFileState.TooLarge -> return MemoryWrite.Refused(MemoryRefusal.FILE_TOO_LARGE)
            MemoryFileState.Absent -> if (expectedSha256 != null) return MemoryWrite.Changed(current)
            is MemoryFileState.Present ->
                if (expectedSha256 == null || current.sha256 != expectedSha256) return MemoryWrite.Changed(current)
        }
        val before = (current as? MemoryFileState.Present)?.text
        if (content == null) {
            files.remove(projectId to file)
            return MemoryWrite.Written(before, null)
        }
        put(projectId, file, content)
        return MemoryWrite.Written(before, memorySha256(content))
    }
}
