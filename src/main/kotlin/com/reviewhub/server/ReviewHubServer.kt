package com.reviewhub.server

import com.reviewhub.core.ChangeStore
import com.reviewhub.model.*
import com.reviewhub.util.FuzzyMatchUtil
import com.reviewhub.util.GitCommitUtil
import com.reviewhub.util.PathUtil
import com.reviewhub.util.ReviewHubPaths
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class ReviewHubServer(
    val store: ChangeStore,
    private val preferredPort: Int = 49182,
    private val workspacePath: String? = null
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; isLenient = true }
    private val compactJson = Json { prettyPrint = false; ignoreUnknownKeys = true; isLenient = true }
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null
    var port: Int = preferredPort
        private set
    var token: String = UUID.randomUUID().toString()
        private set

    var diagnosticsProvider: ((workspace: String, path: String, minSeverity: String) -> List<EditorDiagnostic>)? = null

    // Active SSE sessions: sessionId -> HttpExchange
    private val sseSessions = ConcurrentHashMap<String, HttpExchange>()

    fun start(): Int {
        if (!workspacePath.isNullOrBlank()) {
            store.registerWorkspace(workspacePath)
        }
        var boundPort = preferredPort
        var createdServer: HttpServer? = null

        // Try ports from preferredPort to preferredPort + 10
        for (candidate in preferredPort..(preferredPort + 10)) {
            try {
                createdServer = HttpServer.create(InetSocketAddress("127.0.0.1", candidate), 0)
                boundPort = candidate
                break
            } catch (_: Exception) {}
        }

        if (createdServer == null) {
            createdServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            boundPort = createdServer.address.port
        }

        server = createdServer
        port = boundPort
        val exec = Executors.newCachedThreadPool()
        executor = exec
        server?.executor = exec

        registerRoutes(createdServer)
        createdServer.start()

        writeHubJson()
        return port
    }

    fun stop() {
        for ((_, session) in sseSessions) {
            try { session.close() } catch (_: Exception) {}
        }
        sseSessions.clear()
        server?.stop(0)
        server = null
        executor?.shutdownNow()
        executor = null
        removeHubJson()
    }

    private fun registerRoutes(srv: HttpServer) {
        srv.createContext("/healthz") { exchange ->
            sendJson(exchange, 200, buildJsonObject {
                put("ok", true)
                put("version", getVersion())
                put("port", port)
            })
        }

        srv.createContext("/workspaces") { exchange ->
            val list = store.listWorkspaces().toMutableList()
            if (workspacePath != null && workspacePath !in list) {
                list.add(0, workspacePath)
            }
            sendJson(exchange, 200, buildJsonObject {
                putJsonArray("workspaces") {
                    for (ws in list) add(ws)
                }
            })
        }

        srv.createContext("/changes/list") { exchange ->
            val params = parseQueryParams(exchange.requestURI.query)
            val ws = params["workspace"] ?: workspacePath ?: ""
            if (ws.isNotBlank()) {
                store.registerWorkspace(ws)
            }
            val changes = store.listChanges(ws)
            sendJson(exchange, 200, json.encodeToJsonElement(ListChangesResponse(changes)))
        }

        srv.createContext("/changes/get") { exchange ->
            val params = parseQueryParams(exchange.requestURI.query)
            val changeId = params["changeId"] ?: ""
            val ws = params["workspace"] ?: workspacePath
            val cs = store.getChange(changeId, ws)
            if (cs != null) {
                sendJson(exchange, 200, json.encodeToJsonElement(GetChangeResponse(cs)))
            } else {
                sendJson(exchange, 404, buildJsonObject { put("error", "Change not found") })
            }
        }

        srv.createContext("/changes/propose") { exchange ->
            if (exchange.requestMethod.equals("POST", ignoreCase = true)) {
                val body = readRequestBody(exchange)
                val obj = json.parseToJsonElement(body).jsonObject
                val rawWs = obj["workspace"]?.jsonPrimitive?.contentOrNull
                val rawPath = obj["path"]?.jsonPrimitive?.content ?: ""
                val content = obj["content"]?.jsonPrimitive?.content ?: ""
                val proposedExists = obj["proposedExists"]?.jsonPrimitive?.booleanOrNull ?: true
                val (ws, path) = resolveWorkspaceAndPath(rawWs, rawPath)
                val cs = store.propose(ws, path, content, proposedExists)
                sendJson(exchange, 200, buildJsonObject {
                    put("changeId", cs.id)
                    put("path", cs.path)
                    put("status", "staged_for_review")
                    put("hunks", json.encodeToJsonElement(cs.hunks))
                })
            } else {
                sendJson(exchange, 405, buildJsonObject { put("error", "Method Not Allowed") })
            }
        }

        srv.createContext("/changes/accept") { exchange ->
            if (exchange.requestMethod.equals("POST", ignoreCase = true)) {
                val body = readRequestBody(exchange)
                val req = json.decodeFromString<DecideRequest>(body)
                val res = store.accept(req.changeId, req.workspace ?: workspacePath, req.path, req.hunkIds, req.customContent)
                if (res != null) {
                    sendJson(exchange, 200, json.encodeToJsonElement(res))
                } else {
                    sendJson(exchange, 404, buildJsonObject { put("error", "Change not found") })
                }
            } else {
                sendJson(exchange, 405, buildJsonObject { put("error", "Method Not Allowed") })
            }
        }

        srv.createContext("/changes/reject") { exchange ->
            if (exchange.requestMethod.equals("POST", ignoreCase = true)) {
                val body = readRequestBody(exchange)
                val req = json.decodeFromString<DecideRequest>(body)
                val res = store.reject(req.changeId, req.workspace ?: workspacePath, req.path, req.hunkIds, reviewNote = req.reviewNote)
                if (res != null) {
                    sendJson(exchange, 200, json.encodeToJsonElement(res))
                } else {
                    sendJson(exchange, 404, buildJsonObject { put("error", "Change not found") })
                }
            } else {
                sendJson(exchange, 405, buildJsonObject { put("error", "Method Not Allowed") })
            }
        }

        srv.createContext("/checkpoint/set") { exchange ->
            val body = readRequestBody(exchange)
            val obj = if (body.isNotEmpty()) json.parseToJsonElement(body).jsonObject else JsonObject(emptyMap())
            val ws = obj["workspace"]?.jsonPrimitive?.content ?: workspacePath ?: ""
            val info = store.setCheckpoint(ws)
            sendJson(exchange, 200, json.encodeToJsonElement(info))
        }

        srv.createContext("/checkpoint/clear") { exchange ->
            val body = readRequestBody(exchange)
            val obj = if (body.isNotEmpty()) json.parseToJsonElement(body).jsonObject else JsonObject(emptyMap())
            val ws = obj["workspace"]?.jsonPrimitive?.content ?: workspacePath ?: ""
            val ok = store.clearCheckpoint(ws)
            sendJson(exchange, 200, buildJsonObject { put("ok", ok) })
        }

        srv.createContext("/checkpoint/rollback") { exchange ->
            val body = readRequestBody(exchange)
            val obj = if (body.isNotEmpty()) json.parseToJsonElement(body).jsonObject else JsonObject(emptyMap())
            val ws = obj["workspace"]?.jsonPrimitive?.content ?: workspacePath ?: ""
            val files = store.rollbackToCheckpoint(ws)
            sendJson(exchange, 200, buildJsonObject {
                put("reverted", files.size)
                put("files", json.encodeToJsonElement(files))
            })
        }

        srv.createContext("/changes/status") { exchange ->
            val params = parseQueryParams(exchange.requestURI.query)
            val ws = params["workspace"] ?: workspacePath ?: ""
            val path = params["path"]
            val changeId = params["changeId"]
            val status = store.getReviewStatus(ws, path, changeId)
            sendJson(exchange, 200, json.encodeToJsonElement(status))
        }

        srv.createContext("/checkpoint/info") { exchange ->
            val params = parseQueryParams(exchange.requestURI.query)
            val ws = params["workspace"] ?: workspacePath ?: ""
            val info = store.checkpointInfo(ws)
            sendJson(exchange, 200, buildJsonObject {
                put("checkpoint", if (info != null) json.encodeToJsonElement(info) else JsonNull)
            })
        }

        srv.createContext("/file/read") { exchange ->
            val params = parseQueryParams(exchange.requestURI.query)
            val ws = params["workspace"] ?: workspacePath ?: ""
            val path = params["path"] ?: ""
            val content = store.readFile(ws, path)
            sendJson(exchange, 200, buildJsonObject {
                put("exists", content.isNotEmpty() || File(ws, path).exists())
                put("content", content)
            })
        }

        // ================= MCP PROTOCOL (SSE & JSON-RPC) =================
        srv.createContext("/sse") { exchange ->
            handleMcpSse(exchange)
        }

        srv.createContext("/message") { exchange ->
            handleMcpMessage(exchange)
        }

        srv.createContext("/mcp") { exchange ->
            // Direct Streamable HTTP MCP endpoint
            handleMcpMessage(exchange)
        }
    }

    private fun handleMcpSse(exchange: HttpExchange) {
        val sessionId = UUID.randomUUID().toString()
        val headers = exchange.responseHeaders
        headers.set("Content-Type", "text/event-stream; charset=utf-8")
        headers.set("Cache-Control", "no-cache")
        headers.set("Connection", "keep-alive")
        headers.set("Access-Control-Allow-Origin", "*")

        exchange.sendResponseHeaders(200, 0)
        val os = exchange.responseBody

        // Initial SSE endpoint event as per MCP specification
        val endpointEvent = "event: endpoint\ndata: /message?sessionId=$sessionId\n\n"
        os.write(endpointEvent.toByteArray(StandardCharsets.UTF_8))
        os.flush()

        sseSessions[sessionId] = exchange
    }

    private fun handleMcpMessage(exchange: HttpExchange) {
        exchange.responseHeaders.set("Access-Control-Allow-Origin", "*")
        exchange.responseHeaders.set("Access-Control-Allow-Headers", "*")
        exchange.responseHeaders.set("Access-Control-Allow-Methods", "POST, GET, OPTIONS")

        if (exchange.requestMethod.equals("OPTIONS", ignoreCase = true)) {
            exchange.sendResponseHeaders(204, -1)
            return
        }

        val body = readRequestBody(exchange)
        if (body.isEmpty()) {
            exchange.sendResponseHeaders(400, -1)
            exchange.close()
            return
        }

        val requestElement = try {
            json.parseToJsonElement(body)
        } catch (e: Exception) {
            sendJson(exchange, 400, buildJsonObject { put("error", "Invalid JSON: ${e.message}") })
            return
        }
        if (requestElement !is JsonObject) {
            exchange.sendResponseHeaders(400, -1)
            exchange.close()
            return
        }

        val id = requestElement["id"]
        val method = requestElement["method"]?.jsonPrimitive?.content ?: ""
        val params = requestElement["params"]?.jsonObject ?: JsonObject(emptyMap())
        val queryParams = parseQueryParams(exchange.requestURI.query)
        val sessionId = queryParams["sessionId"]

        if (id == null && method.startsWith("notifications/")) {
            exchange.sendResponseHeaders(202, -1)
            exchange.close()
            return
        }

        val responseJson = try {
            processMcpMethod(id, method, params)
        } catch (e: Throwable) {
            buildJsonObject {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id)
                putJsonObject("error") {
                    put("code", -32603)
                    put("message", e.message ?: "Internal error")
                }
            }
        }

        if (sessionId != null) {
            val sseExchange = sseSessions[sessionId]
            if (sseExchange != null) {
                try {
                    val sseData = "event: message\ndata: ${compactJson.encodeToString(responseJson)}\n\n"
                    synchronized(sseExchange) {
                        sseExchange.responseBody.write(sseData.toByteArray(StandardCharsets.UTF_8))
                        sseExchange.responseBody.flush()
                    }
                } catch (_: Exception) {
                    sseSessions.remove(sessionId)
                    try { sseExchange.close() } catch (_: Exception) {}
                }
            }
        }

        sendJson(exchange, 200, responseJson)
    }

    private fun processMcpMethod(id: JsonElement?, method: String, params: JsonObject): JsonObject {
        return when (method) {
            "initialize" -> {
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    if (id != null) put("id", id)
                    putJsonObject("result") {
                        put("protocolVersion", "2024-11-05")
                        putJsonObject("capabilities") {
                            putJsonObject("tools") {
                                put("listChanged", true)
                            }
                        }
                        putJsonObject("serverInfo") {
                            put("name", "review-hub")
                            put("version", getVersion())
                        }
                    }
                }
            }

            "notifications/initialized" -> {
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    if (id != null) put("id", id)
                    putJsonObject("result") {}
                }
            }

            "tools/list" -> {
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    if (id != null) put("id", id)
                    putJsonObject("result") {
                        putJsonArray("tools") {
                            add(toolSchema(
                                "propose_edit",
                                "Stage a partial file edit for IDE review and sync to disk for build/test (prefer over propose_write for existing files).",
                                mapOf(
                                    "path" to "string",
                                    "old_string" to "string",
                                    "new_string" to "string",
                                    "replace_all" to "boolean"
                                ),
                                listOf("path", "old_string", "new_string")
                            ))
                            add(toolSchema(
                                "propose_write",
                                "Stage a new file or full file replacement for IDE review and sync to disk for build/test.",
                                mapOf(
                                    "path" to "string",
                                    "content" to "string"
                                ),
                                listOf("path", "content")
                            ))
                            add(toolSchema(
                                "propose_delete",
                                "Stage a file deletion for IDE review and remove from disk for build/test.",
                                mapOf("path" to "string"),
                                listOf("path")
                            ))
                            add(toolSchema(
                                "read_file",
                                "Read file content including staged edits (use start_line/end_line for partial reads).",
                                mapOf(
                                    "path" to "string",
                                    "start_line" to "integer",
                                    "end_line" to "integer"
                                ),
                                listOf("path")
                            ))
                            add(toolSchema(
                                "list_changes",
                                "List pending staged file changes.",
                                emptyMap(),
                                emptyList()
                            ))
                            add(toolSchema(
                                "get_change",
                                "Get staged hunks for a changeId.",
                                mapOf("changeId" to "string"),
                                listOf("changeId")
                            ))
                            add(toolSchema(
                                "get_review_status",
                                "Get review status and pending/accepted/rejected hunk counts for workspace or specific file.",
                                mapOf("path" to "string", "changeId" to "string"),
                                emptyList()
                            ))
                            add(toolSchema(
                                "create_checkpoint",
                                "Create a named step checkpoint in the timeline so you can step back if subsequent edits break.",
                                mapOf("name" to "string", "workspace" to "string"),
                                emptyList()
                            ))
                            add(toolSchema(
                                "list_checkpoints",
                                "List all step checkpoints in the workspace timeline.",
                                mapOf("workspace" to "string"),
                                emptyList()
                            ))
                            add(toolSchema(
                                "rollback_checkpoint",
                                "Revert all AI edits back to a specific checkpoint or the initial baseline.",
                                mapOf("checkpoint_id" to "string", "workspace" to "string"),
                                emptyList()
                            ))
                            add(toolSchema(
                                "accept_and_commit",
                                "Accept all pending review changes and commit them to Git with conventional commit message and optional branch.",
                                mapOf("message" to "string", "branch" to "string", "workspace" to "string"),
                                emptyList()
                            ))
                            add(toolSchema(
                                "get_editor_diagnostics",
                                "Get real-time compiler, syntax, and linter errors/warnings for a file directly from IntelliJ's code analyzer.",
                                mapOf(
                                    "path" to "string",
                                    "min_severity" to "string"
                                ),
                                listOf("path")
                            ))
                        }
                    }
                }
            }

            "tools/call" -> {
                val toolName = params["name"]?.jsonPrimitive?.content ?: ""
                val args = params["arguments"]?.jsonObject ?: JsonObject(emptyMap())
                val toolResult = executeMcpTool(toolName, args)

                buildJsonObject {
                    put("jsonrpc", "2.0")
                    if (id != null) put("id", id)
                    putJsonObject("result") {
                        putJsonArray("content") {
                            addJsonObject {
                                put("type", "text")
                                put("text", toolResult)
                            }
                        }
                    }
                }
            }

            else -> {
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    if (id != null) put("id", id)
                    putJsonObject("error") {
                        put("code", -32601)
                        put("message", "Method not found: $method")
                    }
                }
            }
        }
    }

    private fun resolveWorkspaceAndPath(explicitWs: String?, rawPath: String): Pair<String, String> {
        val candidates = (store.listWorkspaces() + listOfNotNull(workspacePath))
            .map { PathUtil.normalizeWorkspace(it) }
            .filter { it.isNotEmpty() }
            .distinct()

        if (!explicitWs.isNullOrBlank()) {
            val normWs = PathUtil.normalizeWorkspace(explicitWs)
            return Pair(normWs, PathUtil.toWorkspaceRelativePath(normWs, rawPath))
        }

        if (rawPath.isNotBlank()) {
            // 1. Check if rawPath is an absolute path inside one of the known workspaces
            for (ws in candidates.sortedByDescending { it.length }) {
                val rel = PathUtil.toRelativePath(ws, rawPath)
                if (rel != null) {
                    return Pair(ws, rel)
                }
            }

            // 2. Check if rawPath matches an active staged change or existing file in a known workspace
            val defaultWs = PathUtil.normalizeWorkspace(workspacePath ?: candidates.firstOrNull() ?: "")
            if (candidates.size > 1) {
                val matchedWs = candidates.firstOrNull { ws ->
                    store.findChangeByPath(ws, rawPath) != null
                } ?: candidates.firstOrNull { ws ->
                    File(ws, PathUtil.toWorkspaceRelativePath(ws, rawPath)).exists()
                }
                if (matchedWs != null) {
                    return Pair(matchedWs, PathUtil.toWorkspaceRelativePath(matchedWs, rawPath))
                }
            }
            return Pair(defaultWs, PathUtil.toWorkspaceRelativePath(defaultWs, rawPath))
        }

        val fallbackWs = PathUtil.normalizeWorkspace(workspacePath ?: candidates.firstOrNull() ?: "")
        return Pair(fallbackWs, "")
    }

    private fun executeMcpTool(name: String, args: JsonObject): String {
        val explicitWs = args["workspace"]?.jsonPrimitive?.contentOrNull
        val rawPath = args["path"]?.jsonPrimitive?.contentOrNull ?: ""
        val (targetWs, targetPath) = resolveWorkspaceAndPath(explicitWs, rawPath)

        return when (name) {
            "propose_edit" -> {
                val oldString = args["old_string"]?.jsonPrimitive?.content ?: ""
                val newString = args["new_string"]?.jsonPrimitive?.content ?: ""
                val replaceAll = args["replace_all"]?.jsonPrimitive?.booleanOrNull ?: false
                val currentText = store.readFile(targetWs, targetPath)

                val replaced = if (oldString.isEmpty() && currentText.isEmpty()) {
                    newString
                } else {
                    FuzzyMatchUtil.findAndReplace(currentText, oldString, newString, replaceAll)
                }

                if (replaced == null) {
                    val fileExists = File(targetWs, targetPath).exists() || store.findChangeByPath(targetWs, targetPath) != null
                    val errMsg = when {
                        !fileExists -> "File does not exist: $targetPath (use propose_write to create a new file)"
                        oldString.isEmpty() -> "old_string cannot be empty when editing a non-empty file: $targetPath (use propose_write to overwrite the entire file)"
                        else -> "Target old_string not found in file: $targetPath (${currentText.lines().size} lines)"
                    }
                    return compactJson.encodeToString(buildJsonObject {
                        put("status", "error")
                        put("error", errMsg)
                    })
                }

                val cs = store.propose(targetWs, targetPath, replaced, proposedExists = true)
                compactJson.encodeToString(buildJsonObject {
                    put("status", "staged_for_review")
                    put("changeId", cs.id)
                    put("hunks", cs.hunks.size)
                    put("diskSynced", true)
                })
            }

            "propose_write" -> {
                val content = args["content"]?.jsonPrimitive?.content ?: ""
                val cs = store.propose(targetWs, targetPath, content, proposedExists = true)
                compactJson.encodeToString(buildJsonObject {
                    put("status", "staged_for_review")
                    put("changeId", cs.id)
                    put("hunks", cs.hunks.size)
                    put("diskSynced", true)
                })
            }

            "propose_delete" -> {
                val cs = store.propose(targetWs, targetPath, "", proposedExists = false)
                compactJson.encodeToString(buildJsonObject {
                    put("status", "staged_for_review")
                    put("changeId", cs.id)
                    put("deleted", true)
                    put("diskSynced", true)
                })
            }

            "read_file" -> {
                val startLine = args["start_line"]?.jsonPrimitive?.intOrNull
                val endLine = args["end_line"]?.jsonPrimitive?.intOrNull
                store.readFile(targetWs, targetPath, startLine, endLine)
            }

            "list_changes" -> {
                val changes = store.listChanges(targetWs)
                compactJson.encodeToString(buildJsonArray {
                    for (c in changes) {
                        addJsonObject {
                            put("id", c.id)
                            put("path", c.path)
                            put("status", c.status)
                            put("added", c.added)
                            put("removed", c.removed)
                            put("pending", c.pending)
                        }
                    }
                })
            }

            "get_change" -> {
                val changeId = args["changeId"]?.jsonPrimitive?.content ?: ""
                val cs = store.getChange(changeId, targetWs)
                if (cs != null) {
                    compactJson.encodeToString(buildJsonObject {
                        put("id", cs.id)
                        put("path", cs.path)
                        put("status", cs.status)
                        if (!cs.proposedExists) put("deleted", true)
                        put("hunks", compactJson.encodeToJsonElement(cs.hunks))
                    })
                } else {
                    "{\"error\":\"Not found\"}"
                }
            }

            "accept" -> {
                val changeId = args["changeId"]?.jsonPrimitive?.content
                val res = store.accept(changeId, targetWs, targetPath)
                if (res != null) compactJson.encodeToString(res) else "{\"error\":\"Not found\"}"
            }

            "reject" -> {
                val changeId = args["changeId"]?.jsonPrimitive?.content
                val reviewNote = args["review_note"]?.jsonPrimitive?.contentOrNull
                val res = store.reject(changeId, targetWs, targetPath, reviewNote = reviewNote)
                if (res != null) compactJson.encodeToString(res) else "{\"error\":\"Not found\"}"
            }

            "get_editor_diagnostics" -> {
                val minSev = args["min_severity"]?.jsonPrimitive?.contentOrNull ?: "ERROR"
                val provider = diagnosticsProvider
                if (provider != null) {
                    val diags = provider(targetWs, targetPath, minSev)
                    compactJson.encodeToString(diags)
                } else {
                    "[]"
                }
            }

            "create_checkpoint", "set_checkpoint" -> {
                val name = args["name"]?.jsonPrimitive?.contentOrNull ?: "Checkpoint"
                val info = store.setCheckpoint(targetWs, name)
                compactJson.encodeToString(info)
            }

            "list_checkpoints" -> {
                val list = store.listCheckpoints(targetWs)
                compactJson.encodeToString(list)
            }

            "clear_checkpoint" -> {
                val ok = store.clearCheckpoint(targetWs)
                "{\"ok\":$ok}"
            }

            "rollback_checkpoint" -> {
                val cpId = args["checkpoint_id"]?.jsonPrimitive?.contentOrNull
                val files = store.rollbackToCheckpoint(targetWs, cpId)
                "{\"status\":\"rolled_back\",\"files_reverted\":${files.size}}"
            }

            "accept_and_commit" -> {
                store.accept(workspace = targetWs)
                val explicitMsg = args["message"]?.jsonPrimitive?.contentOrNull
                val branch = args["branch"]?.jsonPrimitive?.contentOrNull
                val wsChanges = store.listChanges(targetWs)
                val msg = if (!explicitMsg.isNullOrBlank()) explicitMsg else GitCommitUtil.generateConventionalMessage(wsChanges)
                val result = GitCommitUtil.commit(File(targetWs), msg, branch)
                compactJson.encodeToString(result)
            }

            "get_review_status" -> {
                val path = args["path"]?.jsonPrimitive?.contentOrNull
                val changeId = args["changeId"]?.jsonPrimitive?.contentOrNull
                val status = store.getReviewStatus(targetWs, path, changeId)
                compactJson.encodeToString(status)
            }

            "list_workspaces" -> {
                compactJson.encodeToString(store.listWorkspaces())
            }

            else -> "{\"error\":\"Unknown tool: $name\"}"
        }
    }

    private fun toolSchema(name: String, description: String, properties: Map<String, String>, required: List<String>): JsonObject {
        return buildJsonObject {
            put("name", name)
            put("description", description)
            putJsonObject("inputSchema") {
                put("type", "object")
                putJsonObject("properties") {
                    for ((k, v) in properties) {
                        putJsonObject(k) {
                            put("type", v)
                        }
                    }
                }
                if (required.isNotEmpty()) {
                    putJsonArray("required") {
                        for (r in required) add(r)
                    }
                }
            }
        }
    }

    private fun writeHubJson() {
        val hubFile = ReviewHubPaths.getHubJsonFile()
        try {
            hubFile.parentFile?.mkdirs()
            val entry = HubEntry(
                url = "http://127.0.0.1:$port",
                token = token,
                pid = ProcessHandle.current().pid(),
                workspace = workspacePath,
                updatedAt = System.currentTimeMillis()
            )
            hubFile.writeText(json.encodeToString(entry), Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    private fun removeHubJson() {
        val hubFile = ReviewHubPaths.getHubJsonFile()
        if (hubFile.exists()) {
            try { hubFile.delete() } catch (_: Exception) {}
        }
    }

    private fun sendJson(exchange: HttpExchange, statusCode: Int, jsonElement: JsonElement) {
        val responseBytes = json.encodeToString(jsonElement).toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(statusCode, responseBytes.size.toLong())
        exchange.responseBody.use { it.write(responseBytes) }
    }

    private fun readRequestBody(exchange: HttpExchange): String {
        return exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun parseQueryParams(query: String?): Map<String, String> {
        if (query == null || query.isEmpty()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (param in query.split("&")) {
            val parts = param.split("=", limit = 2)
            if (parts.size == 2) {
                map[URLDecoder.decode(parts[0], "UTF-8")] = URLDecoder.decode(parts[1], "UTF-8")
            }
        }
        return map
    }

    companion object {
        private val bundledVersion: String by lazy {
            ReviewHubServer::class.java.getResourceAsStream("/META-INF/gradle.properties")?.use { stream ->
                java.util.Properties().apply { load(stream) }.getProperty("pluginVersion")?.trim()
            } ?: "unknown"
        }

        fun getVersion(): String {
            return try {
                val pluginId = com.intellij.openapi.extensions.PluginId.getId("com.reviewhub.jetbrains")
                com.intellij.ide.plugins.PluginManager.getInstance().findEnabledPlugin(pluginId)?.version ?: bundledVersion
            } catch (_: Throwable) {
                bundledVersion
            }
        }
    }
}
