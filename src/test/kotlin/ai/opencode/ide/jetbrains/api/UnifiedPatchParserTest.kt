package ai.opencode.ide.jetbrains.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UnifiedPatchParserTest {

    @Test
    fun reconstructsFullFileGitPatch() {
        val patch = """
            diff --git a/mock-change.txt b/mock-change.txt
            index 170bfe9..bf269f4 100644
            --- a/mock-change.txt
            +++ b/mock-change.txt
            @@ -1,3 +1,3 @@
             line1
            -old line
            +new line
             line3
        """.trimIndent() + "\n"
        val result = UnifiedPatchParser.reconstruct(patch)
        assertNotNull(result)
        assertEquals("line1\nold line\nline3\n", result?.before)
        assertEquals("line1\nnew line\nline3\n", result?.after)
    }

    @Test
    fun reconstructsAddedFile() {
        val patch = """
            diff --git a/new.txt b/new.txt
            new file mode 100644
            index 0000000..1111111
            --- /dev/null
            +++ b/new.txt
            @@ -0,0 +1,2 @@
            +first
            +second
        """.trimIndent() + "\n"
        val result = UnifiedPatchParser.reconstruct(patch)
        assertNotNull(result)
        assertEquals("", result?.before)
        assertEquals("first\nsecond\n", result?.after)
    }

    @Test
    fun reconstructsDeletedFile() {
        val patch = """
            diff --git a/old.txt b/old.txt
            deleted file mode 100644
            index 1111111..0000000
            --- a/old.txt
            +++ /dev/null
            @@ -1,2 +0,0 @@
            -first
            -second
        """.trimIndent() + "\n"
        val result = UnifiedPatchParser.reconstruct(patch)
        assertNotNull(result)
        assertEquals("first\nsecond\n", result?.before)
        assertEquals("", result?.after)
    }

    @Test
    fun preservesMissingTrailingNewlines() {
        val patch = """
            diff --git a/f b/f
            --- a/f
            +++ b/f
            @@ -1 +1 @@
            -old
            \ No newline at end of file
            +new
            \ No newline at end of file
        """.trimIndent() + "\n"
        val result = UnifiedPatchParser.reconstruct(patch)
        assertNotNull(result)
        assertEquals("old", result?.before)
        assertEquals("new", result?.after)
    }

    @Test
    fun reconstructsStructuredPatchWithIndexHeaders() {
        val patch = "Index: file.txt\n===================================================================\n" +
            "--- file.txt\n+++ file.txt\n@@ -1,3 +1,3 @@\n a\n-b\n+c\n d\n"
        val result = UnifiedPatchParser.reconstruct(patch)
        assertNotNull(result)
        assertEquals("a\nb\nd\n", result?.before)
        assertEquals("a\nc\nd\n", result?.after)
    }

    @Test
    fun rejectsPartialMultiHunkPatch() {
        val patch = """
            --- a/f
            +++ b/f
            @@ -1,2 +1,2 @@
            -old
            +new
             same
            @@ -20,2 +20,2 @@
            -old2
            +new2
             same2
        """.trimIndent() + "\n"
        assertNull(UnifiedPatchParser.reconstruct(patch))
    }

    @Test
    fun rejectsMalformedHunkCount() {
        val patch = "--- a/f\n+++ b/f\n@@ -1,5 +1,5 @@\n a\n-b\n+c\n"
        assertNull(UnifiedPatchParser.reconstruct(patch))
    }

    @Test
    fun returnsNullForEmptyPatch() {
        assertNull(UnifiedPatchParser.reconstruct(""))
    }
}
