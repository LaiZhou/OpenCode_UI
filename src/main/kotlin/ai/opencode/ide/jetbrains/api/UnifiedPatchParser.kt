package ai.opencode.ide.jetbrains.api

/**
 * Reconstructs full before/after file contents from a full-file unified patch.
 *
 * OpenCode V2 returns `FileDiff.Info.patch` (unified diff) instead of V1's explicit
 * `before`/`after` fields. Session diffs are requested without a context limit, so the server
 * produces full-file patches. This parser turns those full-file hunks back into the two file
 * versions the IDE diff viewer needs.
 */
object UnifiedPatchParser {

    data class FileContents(val before: String, val after: String)

    private val HUNK_HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@.*$""")
    private const val NO_NEWLINE_MARKER = "\\ No newline at end of file"

    /**
     * Returns null when the patch is empty, malformed, or does not cover a contiguous full file.
     * A valid full-file patch starts at line 1 on either side and contains no gaps between hunks.
     */
    fun reconstruct(patch: String): FileContents? {
        if (patch.isBlank()) return null
        val lines = patch.split('\n')
        val before = StringBuilder()
        val after = StringBuilder()
        var sawHunk = false
        var inHunk = false
        var currentOldStart = 0
        var currentOldCount = 0
        var currentNewCount = 0
        var expectedOldCount = 0
        var expectedNewCount = 0
        var previousOldEnd = 0
        var lastTargets: Set<Target> = emptySet()
        var firstOldStart = -1
        var firstNewStart = -1

        fun finishHunk(): Boolean {
            if (!inHunk) return true
            inHunk = false
            if (currentOldCount != expectedOldCount || currentNewCount != expectedNewCount) {
                return false
            }
            previousOldEnd = currentOldStart + currentOldCount - 1
            return true
        }

        for ((index, raw) in lines.withIndex()) {
            val header = HUNK_HEADER.matchEntire(raw)
            if (header != null) {
                if (!finishHunk()) return null
                val oldStart = header.groupValues[1].toIntOrNull() ?: return null
                val oldCount = header.groupValues[2].toIntOrNull() ?: 1
                val newStart = header.groupValues[3].toIntOrNull() ?: return null
                val newCount = header.groupValues[4].toIntOrNull() ?: 1

                if (!sawHunk) {
                    sawHunk = true
                    firstOldStart = oldStart
                    firstNewStart = newStart
                } else {
                    // A second hunk must continue exactly where the previous one ended;
                    // otherwise unchanged lines between them are missing and the patch
                    // is not a full-file representation.
                    val expectedNextOld = previousOldEnd + 1
                    if (oldCount > 0 && oldStart != expectedNextOld) return null
                }

                inHunk = true
                currentOldStart = oldStart
                currentOldCount = 0
                currentNewCount = 0
                expectedOldCount = oldCount
                expectedNewCount = newCount
                lastTargets = emptySet()
                continue
            }

            if (!inHunk) continue

            if (raw.startsWith("diff --git ") || raw.startsWith("Index: ") || raw.startsWith("====")) {
                if (!finishHunk()) return null
                continue
            }

            if (raw == NO_NEWLINE_MARKER) {
                if (lastTargets.contains(Target.BEFORE)) trimTrailingNewline(before)
                if (lastTargets.contains(Target.AFTER)) trimTrailingNewline(after)
                lastTargets = emptySet()
                continue
            }

            if (raw.isEmpty()) {
                // Trailing final newline after the last diff line. A real blank context line is " ".
                if (index == lines.lastIndex) {
                    if (!finishHunk()) return null
                    continue
                }
                return null
            }

            when (raw.firstOrNull()) {
                ' ' -> {
                    val content = raw.substring(1)
                    before.append(content).append('\n')
                    after.append(content).append('\n')
                    currentOldCount++
                    currentNewCount++
                    lastTargets = setOf(Target.BEFORE, Target.AFTER)
                }
                '-' -> {
                    before.append(raw.substring(1)).append('\n')
                    currentOldCount++
                    lastTargets = setOf(Target.BEFORE)
                }
                '+' -> {
                    after.append(raw.substring(1)).append('\n')
                    currentNewCount++
                    lastTargets = setOf(Target.AFTER)
                }
                else -> {
                    // Unknown line inside a hunk means we cannot trust the reconstruction.
                    return null
                }
            }
        }
        if (!finishHunk() || !sawHunk) return null
        // Full-file patches cover the whole old/new file, so the first hunk must touch line 1
        // on both sides (empty side uses start 0 with count 0).
        val beforeStartsAtFileStart = firstOldStart <= 1
        val afterStartsAtFileStart = firstNewStart <= 1
        if (!beforeStartsAtFileStart && !afterStartsAtFileStart) return null
        return FileContents(before.toString(), after.toString())
    }

    private enum class Target { BEFORE, AFTER }

    private fun trimTrailingNewline(sb: StringBuilder) {
        if (sb.isNotEmpty() && sb[sb.length - 1] == '\n') sb.setLength(sb.length - 1)
    }
}
