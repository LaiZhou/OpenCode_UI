package ai.opencode.ide.jetbrains.integration

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Minimal OpenCode V2 protocol server for client/logic tests.
 * Mirrors the observed 2.5.1 response envelopes: `/api/info`, wrapped session responses,
 * server-wide `/api/event` with `{type, data, location}`, and FileDiff.Info patches.
 */
class FakeOpenCodeV2Server(val port: Int, val projectDir: String) {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    private val sseClients = CopyOnWriteArrayList<OutputStream>()
    val requestedUris = CopyOnWriteArrayList<String>()
    val activePort: Int get() = server.address.port
    @Volatile var activeSessionIds: Set<String> = setOf("s2")
    @Volatile var finalCompletedAt: Long = 29L
    @Volatile var latestAssistantId: String = "msg-final"
    @Volatile var latestFinish: String = "stop"

    val patch = "diff --git a/mock-change.txt b/mock-change.txt\n" +
        "index 170bfe9..bf269f4 100644\n" +
        "--- a/mock-change.txt\n" +
        "+++ b/mock-change.txt\n" +
        "@@ -1,3 +1,3 @@\n" +
        " line1\n" +
        "-old line\n" +
        "+new line\n" +
        " line3\n"

    init {
        server.createContext("/api/event") { ex ->
            requestedUris.add(ex.requestURI.toString())
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.responseHeaders.add("Cache-Control", "no-cache")
            ex.sendResponseHeaders(200, 0)
            val os = ex.responseBody
            sseClients.add(os)
            try {
                os.write("data: {\"id\":\"evt_connected\",\"type\":\"server.connected\",\"data\":{\"stream\":\"fake\"}}\n\n".toByteArray())
                os.flush()
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(1000)
                }
            } catch (_: Exception) {
            } finally {
                sseClients.remove(os)
            }
        }
        server.createContext("/api") { ex -> handleApi(ex) }
        server.executor = Executors.newCachedThreadPool()
    }

    private fun handleApi(ex: HttpExchange) {
        val path = ex.requestURI.path
        requestedUris.add(ex.requestURI.toString())
        when {
            path == "/api/info" -> respond(ex, 200, """{"version":"2.5.1","pid":42,"urls":["http://127.0.0.1:$activePort"],"paths":{},"capabilities":{"persistentPty":true}}""")
            path == "/api/session" && ex.requestMethod == "GET" -> {
                val cursor = query(ex).containsKey("cursor")
                if (cursor) {
                    respond(ex, 200, """{"data":[],"cursor":{"previous":null,"next":null}}""")
                } else {
                    val dir = jsonEscape(projectDir)
                    respond(ex, 200, """{"data":[{"id":"s1","projectID":"p1","title":"Parent","time":{"created":1,"updated":20},"location":{"directory":"$dir"}},{"id":"s2","parentID":"s1","projectID":"p1","title":"Child","time":{"created":2,"updated":21},"location":{"directory":"$dir"}}],"cursor":{"previous":null,"next":"next-token"}}""")
                }
            }
            path == "/api/session/active" -> {
                val body = activeSessionIds.joinToString(",", prefix = "{\"data\":{", postfix = "}}") { id ->
                    "\"$id\":{\"type\":\"running\"}"
                }
                respond(ex, 200, body)
            }
            path == "/api/session/s1" -> {
                val dir = jsonEscape(projectDir)
                respond(ex, 200, """{"data":{"id":"s1","projectID":"p1","title":"Parent","time":{"created":1,"updated":20},"location":{"directory":"$dir"}}}""")
            }
            path == "/api/session/s2" -> {
                val dir = jsonEscape(projectDir)
                respond(ex, 200, """{"data":{"id":"s2","parentID":"s1","projectID":"p1","title":"Child","time":{"created":2,"updated":21},"location":{"directory":"$dir"}}}""")
            }
            path == "/api/session/s9" -> respond(ex, 200, """{"data":{"id":"s9","projectID":"p9","title":"Other project","time":{"created":3,"updated":22},"location":{"directory":"/some/other/project"}}}""")
            path == "/api/session/s1/message" -> respond(ex, 200, messagesJson())
            path == "/api/session/s1/diff" -> {
                val patchJson = jsonEscape(patch)
                respond(ex, 200, """{"data":[{"file":"mock-change.txt","patch":"$patchJson","additions":1,"deletions":1,"status":"modified"}]}""")
            }
            else -> respond(ex, 404, """{"error":"not found"}""")
        }
    }

    private fun messagesJson(): String {
        return """{"data":[
            {"id":"idle-msg","type":"idle","time":{"created":30}},
            {"id":"$latestAssistantId","type":"assistant","finish":"$latestFinish","time":{"created":25,"completed":$finalCompletedAt},"agent":"build","model":{"providerID":"mock","id":"mock"},"content":[{"type":"text","text":"done"}]},
            {"id":"msg-tools","type":"assistant","finish":"tool-calls","time":{"created":15,"completed":24},"agent":"build","model":{"providerID":"mock","id":"mock"},"content":[{"type":"tool","id":"call1","name":"write","state":{"status":"completed","input":{}},"time":{"created":16}}]},
            {"id":"msg-user","type":"user","time":{"created":10},"text":"do it"}
        ],"cursor":{"previous":null,"next":null}}"""
    }

    private fun query(ex: HttpExchange): Map<String, String> {
        val raw = ex.requestURI.rawQuery ?: return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun jsonEscape(value: String): String =
        com.google.gson.Gson().toJson(value).removeSurrounding("\"")

    private fun respond(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    fun start() { server.start() }
    fun stop() { server.stop(0) }

    fun broadcastV2(eventJson: String) {
        val msg = "data: $eventJson\n\n".toByteArray(Charsets.UTF_8)
        for (client in sseClients) {
            try {
                client.write(msg)
                client.flush()
            } catch (_: Exception) {
                sseClients.remove(client)
            }
        }
    }
}
