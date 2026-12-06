package dev.oai.agents

enum class ApplyDiffMode { UPDATE, CREATE }

private const val endFile = "*** End of File"

private fun String.endsPatch() = startsWith("*** End Patch") || startsWith("*** Update File:") ||
    startsWith("*** Add File:") || startsWith("*** Delete File:")

/**
 * Applies a single Responses apply_patch operation's V4A body to [text] in memory.
 * The caller owns path validation, authorization and persistence. Whitespace-tolerant
 * matching and EOF fallback follow the Python SDK. Malformed or unmatched hunks throw
 * [IllegalArgumentException] without returning a partially modified result.
 */
fun applyDiff(text: String, diff: String, mode: ApplyDiffMode = ApplyDiffMode.UPDATE): String {
    val sample = if (mode == ApplyDiffMode.UPDATE && '\n' in text) text else diff
    val newline = if ("\r\n" in sample) "\r\n" else "\n"
    val patch = diff.split('\n').map { it.trimEnd('\r') }.let {
        if (it.last().isEmpty()) it.dropLast(1) else it
    }
    if (mode == ApplyDiffMode.CREATE) {
        return patch.takeWhile { !it.endsPatch() }.joinToString(newline) {
            require(it.startsWith('+')) { "Expected '+' in a create-file diff" }
            it.drop(1)
        }
    }
    val source = text.replace("\r\n", "\n").split('\n')
    val result = mutableListOf<String>()
    var next = 0
    var searchFrom = 0
    var copied = 0
    while (next < patch.size && !patch[next].endsPatch() && !patch[next].startsWith(endFile)) {
        val headerStart = next
        while (next < patch.size && (patch[next] == "@@" || patch[next].startsWith("@@ "))) next++
        val headerCount = next - headerStart
        require(headerCount > 0 || searchFrom == 0) { "Missing hunk header at line ${next + 1}" }
        patch.subList(headerStart, next).map { it.drop(3) }.filter(String::isNotBlank).forEachIndexed { i, anchor ->
            // The first header may refer back to an enclosing section. Stacked anchors advance.
            val range = (if (i == 0) 0 else searchFrom) until source.size
            val match = range.firstOrNull { source[it] == anchor }
                ?: range.firstOrNull { source[it].trim() == anchor.trim() }
            require(match != null || headerCount == 1) { "Missing nested hunk anchor" }
            if (match != null) searchFrom = maxOf(match + 1, searchFrom)
        }

        val start = next
        while (next < patch.size && !patch[next].startsWith("@@") && !patch[next].startsWith("***")) {
            require(patch[next].isEmpty() || patch[next][0] in " +-") { "Invalid diff line ${next + 1}" }
            next++
        }
        val hunk = patch.subList(start, next)
        val atEnd = patch.getOrNull(next) == endFile
        require(hunk.isNotEmpty() || atEnd) { "Empty diff section at line ${next + 1}" }
        if (atEnd) next++
        val context = hunk.filterNot { it.startsWith('+') }.map { it.drop(1) }
        var line = findHunk(source, context, searchFrom, atEnd)
        for (edit in hunk) {
            if (edit.isEmpty() || edit[0] == ' ') {
                line++
                continue
            }
            require(line >= copied) { "Overlapping hunks" }
            if (line > copied) result.addAll(source.subList(copied, line))
            if (edit[0] == '-') line++ else result.add(edit.drop(1))
            copied = line
        }
        searchFrom = line
    }
    result.addAll(source.subList(copied, source.size))
    return result.joinToString(newline)
}

private fun findHunk(source: List<String>, context: List<String>, from: Int, eof: Boolean): Int {
    // Keep the trailing empty line in the output but ignore it when locating EOF.
    val limit = if (eof && source.last().isEmpty()) source.size - 1 else source.size
    val last = limit - context.size
    fun search(first: Int): Int? {
        for (whitespace in 0..2) {
            for (i in first..last) {
                if (context.indices.all { offset ->
                        val actual = source[i + offset]
                        val wanted = context[offset]
                        when (whitespace) {
                            0 -> actual == wanted
                            1 -> actual.trimEnd() == wanted.trimEnd()
                            else -> actual.trim() == wanted.trim()
                        }
                    }) return i
            }
        }
        return null
    }
    if (eof && last >= 0) search(last)?.let { return it }
    return requireNotNull(search(minOf(from, limit))) { "Diff context not found from line ${from + 1}" }
}
