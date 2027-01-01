package ai.opencode.ide.jetbrains

import com.intellij.openapi.project.Project
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class OpenCodeCommandTest {

    private fun service(): OpenCodeService {
        val mockProject = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getBasePath" -> System.getProperty("java.io.tmpdir")
                "isDisposed" -> false
                "toString" -> "MockProject"
                "hashCode" -> 1
                "equals" -> false
                else -> null
            }
        } as Project
        return OpenCodeService(mockProject)
    }

    @Test
    fun v2StartScriptIsValidPosixShellAndWaitsForServer() {
        val script = service().buildV2LocalStartScript(
            "/opt/opencode bin/opencode", "127.0.0.1", 4096, "pa'ss word", cont = true
        )
        assertTrue(script.contains("OPENCODE_PASSWORD='pa'\\''ss word'"))
        assertTrue(script.contains("__oc_pid=\$!"))
        assertTrue(script.contains("while [ \$__oc_i -lt 150 ]"))
        assertTrue(script.contains("--server 'http://127.0.0.1:4096' --continue"))
        assertTrue(script.contains("kill \$__oc_pid"))
        // /bin/sh -n checks POSIX shell syntax without executing the command.
        val proc = ProcessBuilder("/bin/sh", "-n", "-c", script).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        assertTrue("Invalid shell syntax ($code): $output\n$script", code == 0)
    }
}
