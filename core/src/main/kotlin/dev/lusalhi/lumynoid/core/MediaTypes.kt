package dev.lusalhi.lumynoid.core

/**
 * The media type of a file name, from its extension only: bytes are never sniffed. What the app shows as a type, passes to
 * another app, or tells the model comes from here, never from what a picker or a tool said (AD-33).
 */
object MediaTypes {
    const val UNKNOWN = "application/octet-stream"

    private val byExtension = mapOf(
        "txt" to "text/plain", "text" to "text/plain", "log" to "text/plain", "md" to "text/markdown",
        "markdown" to "text/markdown", "csv" to "text/csv", "tsv" to "text/tab-separated-values",
        "html" to "text/html", "htm" to "text/html", "css" to "text/css", "js" to "text/javascript",
        "mjs" to "text/javascript", "json" to "application/json", "xml" to "application/xml",
        "yaml" to "application/yaml", "yml" to "application/yaml", "toml" to "application/toml",
        "py" to "text/x-python", "kt" to "text/x-kotlin", "java" to "text/x-java", "sh" to "text/x-shellscript",
        "c" to "text/x-c", "h" to "text/x-c", "cpp" to "text/x-c++", "rs" to "text/x-rust", "go" to "text/x-go",
        "sql" to "application/sql", "ini" to "text/plain", "conf" to "text/plain", "cfg" to "text/plain",
        "svg" to "image/svg+xml",
        "pdf" to "application/pdf",
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif",
        "webp" to "image/webp", "bmp" to "image/bmp", "heic" to "image/heic",
        "zip" to "application/zip", "gz" to "application/gzip", "tar" to "application/x-tar",
        "7z" to "application/x-7z-compressed",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "xls" to "application/vnd.ms-excel",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "doc" to "application/msword",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "ppt" to "application/vnd.ms-powerpoint",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "epub" to "application/epub+zip",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "ogg" to "audio/ogg", "m4a" to "audio/mp4",
        "mp4" to "video/mp4", "webm" to "video/webm", "mov" to "video/quicktime",
    )

    private val shape = Regex("[a-z0-9][a-z0-9!#$&^_.+-]{0,126}/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}")

    /** The type of [name] by its extension, [UNKNOWN] when the extension is missing or not known. */
    fun forName(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.lastIndex) return UNKNOWN
        return byExtension[name.substring(dot + 1).lowercase()] ?: UNKNOWN
    }

    /** True for a type the preview may show as text: every `text` type and the structured text types. */
    fun isText(mediaType: String): Boolean {
        val type = mediaType.substringBefore(';').trim().lowercase()
        return type.startsWith("text/") || type in structuredText
    }

    private val structuredText = setOf(
        "application/json", "application/xml", "application/yaml", "application/toml", "application/sql",
        "image/svg+xml",
    )

    /** [declared] when it is a plain `type/subtype`, [fallback] otherwise: a provider's own claim is never passed on as is. */
    fun clean(declared: String?, fallback: String = UNKNOWN): String {
        val type = declared?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return if (shape.matches(type)) type else fallback
    }
}
