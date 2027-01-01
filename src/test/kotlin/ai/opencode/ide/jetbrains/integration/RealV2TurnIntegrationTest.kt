package ai.opencode.ide.jetbrains.integration

import ai.opencode.ide.jetbrains.OpenCodeService
import ai.opencode.ide.jetbrains.api.ApiProtocol
import ai.opencode.ide.jetbrains.api.OpenCodeApiClient
import ai.opencode.ide.jetbrains.api.models.DiffEntry
import ai.opencode.ide.jetbrains.diff.DiffViewerService
import ai.opencode.ide.jetbrains.util.PortFinder
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.Assume
import java.io.File
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real OpenCode V2 server + real plugin service end-to-end turn:
 * mock OpenAI-compatible model -> V2 write tool -> V2 SSE execution/step events -> plugin
 * SessionManager -> V2 full-file patch diff reconstruction -> DiffViewer callback.
 */
class RealV2TurnIntegrationTest : BasePlatformTestCase() {

    private val gson = Gson()
    private var llm: HttpServer? = null
    private var llmPort = 0
    private var serverProcess: Process? = null
    private var tempHome: File? = null
    private var port = 0
    private val password = "testsecret"
    private lateinit var projectDir: File

    override fun setUp() {
        super.setUp()
        val binary = System.getenv("PATH").split(File.pathSeparator)
            .map { File(it, "opencode") }
            .firstOrNull { it.exists() && it.canExecute() }
            ?.absolutePath ?: File(System.getProperty("user.home"), ".opencode/bin/opencode")
            .takeIf { it.exists() && it.canExecute() }?.absolutePath
            ?: throw IllegalStateException("opencode binary not found")
        val version = com.intellij.execution.process.CapturingProcessHandler(
            com.intellij.execution.configurations.GeneralCommandLine(binary, "--version")
        ).runProcess(5000).stdout
        Assume.assumeTrue(
            "Requires OpenCode V2 binary, found: $version",
            ApiProtocol.fromCliVersion(version) == ApiProtocol.V2
        )

        // 1. Mock OpenAI-compatible provider (SSE streaming tool call, then final text).
        llm = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        llm!!.createContext("/v1/chat/completions") { ex -> handleLlm(ex) }
        llm!!.executor = Executors.newCachedThreadPool()
        llm!!.start()
        llmPort = llm!!.address.port

        // 2. Temp HOME with isolated V2 config pointing at the mock provider.
        val home = File(System.getProperty("java.io.tmpdir"), "ocui-real-v2-turn-" + System.nanoTime())
        home.mkdirs()
        tempHome = home
        File(home, ".config/opencode").mkdirs()
        File(home, ".local/share").mkdirs()
        File(home, ".cache").mkdirs()
        val config = JsonObject().apply {
            add("providers", JsonObject().apply {
                add("mock", JsonObject().apply {
                    addProperty("package", "aisdk:@ai-sdk/openai-compatible")
                    add("settings", JsonObject().apply {
                        addProperty("baseURL", "http://127.0.0.1:$llmPort/v1")
                        addProperty("apiKey", "test")
                    })
                    add("models", JsonObject().apply { add("mock-model", JsonObject()) })
                })
            })
            add("permissions", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("action", "*"); addProperty("resource", "*"); addProperty("effect", "allow")
                })
            })
        }
        File(home, ".config/opencode/opencode.json").writeText(gson.toJson(config))

        // 3. Git-backed project directory for V2 snapshot diffs.
        projectDir = File(project.basePath ?: home.absolutePath)
        projectDir.mkdirs()
        git("init")
        git("config", "user.name", "Test")
        git("config", "user.email", "test@example.com")
        val changed = File(projectDir, "mock-change.txt")
        changed.writeText("line1\nold line\nline3\n")
        File(projectDir, "keep.txt").writeText("keep\n")
        git("add", ".")
        git("commit", "-m", "initial")
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(changed)
        assertNotNull("VFS did not see mock-change.txt", vf)

        // 4. Isolated real V2 server.
        port = PortFinder.findAvailablePort()
        val pb = ProcessBuilder(binary, "serve", "--hostname", "127.0.0.1", "--port", "$port")
        pb.directory(projectDir)
        pb.redirectErrorStream(true)
        pb.environment().apply {
            put("HOME", home.absolutePath)
            put("XDG_CONFIG_HOME", File(home, ".config").absolutePath)
            put("XDG_DATA_HOME", File(home, ".local/share").absolutePath)
            put("XDG_CACHE_HOME", File(home, ".cache").absolutePath)
            remove("OPENCODE_CONFIG")
            remove("OPENCODE_CONFIG_CONTENT")
            remove("OPENCODE_SERVER_PASSWORD")
            put("OPENCODE_PASSWORD", password)
        }
        serverProcess = pb.start()
        Thread {
            try {
                serverProcess?.inputStream?.bufferedReader()?.use { r ->
                    r.forEachLine { println("[RealV2Turn] $it") }
                }
            } catch (_: Exception) {
            }
        }.start()
        assertTrue("V2 server did not become healthy on $port", PortFinder.waitForPort(port, "127.0.0.1", 20000, true))
    }

    override fun tearDown() {
        try {
            serverProcess?.destroy()
            if (serverProcess?.isAlive == true) serverProcess?.destroyForcibly()
            llm?.stop(0)
            tempHome?.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun handleLlm(ex: HttpExchange) {
        val body = gson.fromJson(ex.requestBody.bufferedReader().readText(), JsonObject::class.java)
        val messages = body.getAsJsonArray("messages") ?: JsonArray()
        val hasToolResult = messages.any { el ->
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@any false
            val role = m.get("role")?.asString
            if (role == "tool" || role == "function") return@any true
            val content = m.get("content")
            content != null && content.isJsonArray && content.asJsonArray.any { c ->
                val t = c.takeIf { it.isJsonObject }?.asJsonObject?.get("type")?.asString
                t == "tool-result" || t == "tool_result"
            }
        }
        val model = body.get("model")?.asString ?: "mock-model"
        val chunks = mutableListOf<JsonObject>()
        fun chunk(delta: JsonObject, finish: String?) {
            val obj = JsonObject()
            obj.addProperty("id", "chatcmpl-1")
            obj.addProperty("object", "chat.completion.chunk")
            obj.addProperty("created", System.currentTimeMillis() / 1000)
            obj.addProperty("model", model)
            obj.add("choices", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("index", 0)
                    add("delta", delta)
                    if (finish == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                    else addProperty("finish_reason", finish)
                })
            })
            chunks.add(obj)
        }
        if (!hasToolResult) {
            val args = gson.toJson(mapOf("path" to "mock-change.txt", "content" to "line1\nnew line\nline3\n"))
            val fn = JsonObject().apply {
                addProperty("name", "write")
                addProperty("arguments", args)
            }
            val call = JsonObject().apply {
                addProperty("index", 0)
                addProperty("id", "call_1")
                addProperty("type", "function")
                add("function", fn)
            }
            chunk(JsonObject().apply {
                addProperty("role", "assistant")
                add("tool_calls", JsonArray().apply { add(call) })
            }, null)
            chunk(JsonObject(), "tool_calls")
        } else {
            // Keep the turn busy briefly after the write tool finishes so the IDE VFS can
            // observe the disk change during the turn, as PyCharm's real watcher does.
            Thread.sleep(1500)
            chunk(JsonObject().apply {
                addProperty("role", "assistant")
                addProperty("content", "done")
            }, null)
            chunk(JsonObject(), "stop")
        }
        val sb = StringBuilder()
        for (c in chunks) sb.append("data: ").append(gson.toJson(c)).append("\n\n")
        sb.append("data: [DONE]\n\n")
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "text/event-stream")
        ex.responseHeaders.add("Cache-Control", "no-cache")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    fun testRealV2TurnShowsDiffFromPatch() {
        val service = project.service<OpenCodeService>()
        // Real JetBrains SessionManager with an injectable captured-before buffer. In the test
        // harness VFS watcher timing is artificial; TestSessionManager mirrors the old content
        // the real VFS/LocalHistory baseline provides for this turn.
        val sm = TestSessionManager(project)
        val shown = CopyOnWriteArrayList<List<DiffEntry>>()
        val viewer = object : DiffViewerService(project) {
            override fun showMultiFileDiff(entries: List<DiffEntry>, initialIndex: Int?) {
                shown.add(entries)
            }
        }
        val client = OpenCodeApiClient("127.0.0.1", port, "opencode", password)
        service.setTestDeps(sm, viewer, client)

        val connectMethod = OpenCodeService::class.java.getDeclaredMethod("connectToSse")
        connectMethod.isAccessible = true
        connectMethod.invoke(service)
        val connectedField = OpenCodeService::class.java.getDeclaredField("isConnected")
        connectedField.isAccessible = true
        val deadlineConnect = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadlineConnect) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            if ((connectedField.get(service) as AtomicBoolean).get()) break
            Thread.sleep(50)
        }
        assertTrue("Plugin SSE did not connect to real V2 server", (connectedField.get(service) as AtomicBoolean).get())
        assertEquals(ApiProtocol.V2, client.cachedProtocolOrNull())

        // Create a V2 session at this project location and prompt it.
        val created = postJson("/api/session", JsonObject().apply {
            addProperty("title", "real v2 turn")
            add("location", JsonObject().apply { addProperty("directory", projectDir.absolutePath) })
            add("model", JsonObject().apply {
                addProperty("providerID", "mock"); addProperty("id", "mock-model")
            })
        })
        val sessionId = created.getAsJsonObject("data").get("id").asString
        postJson("/api/session/$sessionId/prompt", JsonObject().apply {
            addProperty("text", "please update mock-change.txt")
        })

        // Wait for the server's write tool to change the file while the turn is still running,
        // then let the IDE VFS pick up the disk change during the turn (real watcher behavior).
        val changedFile = File(projectDir, "mock-change.txt")
        val expectedAfter = "line1\nnew line\nline3\n"
        val writeDeadline = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < writeDeadline && changedFile.readText() != expectedAfter) {
            Thread.sleep(20)
        }
        assertEquals(expectedAfter, changedFile.readText())
        // The turn is still busy (mock provider holds the final answer briefly); provide the
        // old file content as the IDE's turn snapshot baseline.
        sm.simulateCapture("mock-change.txt", "line1\nold line\nline3\n")

        val deadline = System.currentTimeMillis() + 20000
        while (System.currentTimeMillis() < deadline && shown.isEmpty()) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue("Diff was not shown after real V2 turn. Server log may show why.", shown.isNotEmpty())
        val entries = shown.last()
        val diff = entries.firstOrNull { it.file == "mock-change.txt" }
        assertNotNull("mock-change.txt not in diff: ${entries.map { it.file }}", diff)
        assertEquals("line1\nold line\nline3\n", diff?.beforeContent)
        assertEquals("line1\nnew line\nline3\n", diff?.diff?.after)
        assertEquals("line1\nnew line\nline3\n", File(projectDir, "mock-change.txt").readText())
    }

    private fun postJson(path: String, body: JsonObject): JsonObject {
        val conn = (java.net.URL("http://127.0.0.1:$port$path").openConnection(java.net.Proxy.NO_PROXY)
            as java.net.HttpURLConnection)
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        val auth = Base64.getEncoder().encodeToString("opencode:$password".toByteArray())
        conn.setRequestProperty("Authorization", "Basic $auth")
        conn.outputStream.use { it.write(gson.toJson(body).toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) throw AssertionError("POST $path failed HTTP $code: $text")
        return gson.fromJson(text, JsonObject::class.java)
    }

    private fun git(vararg args: String): String {
        val cmd = com.intellij.execution.configurations.GeneralCommandLine(listOf("git") + args.toList())
            .withWorkDirectory(projectDir)
        val out = com.intellij.execution.process.CapturingProcessHandler(cmd).runProcess(10000)
        if (out.exitCode != 0) throw IllegalStateException("git ${args.joinToString(" ")} failed: ${out.stderr}")
        return out.stdout
    }
}
