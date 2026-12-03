package works.resolve.key.ui

/** Host paths, never interpreted relative to Android's filesystem or home. */
internal object HostDirectory {
    const val PROJECTS = "~/Projects"

    fun parent(cwd: String): String? = if (cwd == "/") null else resolve(cwd, "..")

    fun resolve(cwd: String, path: String): String {
        val target = when {
            path.startsWith('/') || path == "~" || path.startsWith("~/") -> path
            else -> "$cwd/$path"
        }
        val homeRelative = target.startsWith('~')
        val parts = mutableListOf<String>()
        for (part in target.removePrefix("~").split('/')) {
            when (part) {
                "", "." -> Unit

                ".." -> if (parts.lastOrNull()?.let { it != ".." } == true) {
                    parts.removeAt(parts.lastIndex)
                } else if (homeRelative) {
                    // The client doesn't know the host home, so only the host can resolve this.
                    parts += part
                }

                else -> parts += part
            }
        }
        val suffix = parts.joinToString("/")
        return if (homeRelative && suffix.isEmpty()) {
            "~"
        } else {
            (if (homeRelative) "~/" else "/") + suffix
        }
    }

    /** The endpoint accepts prompt text, so quote a path prefix rather than splitting at spaces. */
    fun completionText(query: String): String =
        if (query.isEmpty() || '"' in query) query else "\"$query"
}

/** A browser for host directories, whose selected path is independent of its text filter. */
data class DirectoryPickerState(
    val cwd: String,
    val query: String = "",
    val folders: List<HostFolder> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val moveConflict: Boolean = false
) {
    val parent: String? get() = HostDirectory.parent(cwd)
}

data class HostFolder(val label: String, val path: String)
