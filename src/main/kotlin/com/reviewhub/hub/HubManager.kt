package com.reviewhub.hub

import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.wm.ToolWindowManager
import com.reviewhub.core.ChangeStore
import com.reviewhub.inline.ReviewHubInlineReview
import com.reviewhub.model.*
import com.reviewhub.server.ReviewHubServer
import com.reviewhub.util.PathUtil
import com.reviewhub.util.ReviewHubPaths
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.CopyOnWriteArrayList

@Service(Service.Level.PROJECT)
class HubManager(private val project: Project) : Disposable {
    private val logger = Logger.getInstance(HubManager::class.java)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    val store: ChangeStore = ChangeStore()
    private var embeddedServer: ReviewHubServer? = null

    val isLocalStore: Boolean
        get() = embeddedServer != null

    var client: HubClient? = null
        private set

    @Volatile
    var changes: List<ChangeSummary> = emptyList()
        private set

    @Volatile
    private var pendingByNormPath: Map<String, ChangeSummary> = emptyMap()

    val hasPendingChanges: Boolean
        get() = pendingByNormPath.isNotEmpty()

    private var lastHubJsonTime: Long = 0L
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var pollingTimer: Timer? = null

    init {
        setupStoreListener()
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!project.isDisposed) {
                initEmbeddedServerAndConnect()
            }
        }
        startPolling()
    }

    private fun initEmbeddedServerAndConnect() {
        // 1. First, check if another Review Hub instance is already running
        val existingEntry = readHubEntry()
        if (existingEntry != null) {
            val candidate = HubClient(existingEntry.url, existingEntry.token)
            if (candidate.healthCheck()) {
                client = candidate
                logger.info("Connected to existing Review Hub server at ${existingEntry.url}")
                refresh()
                return
            }
        }

        // 2. Start our native embedded Kotlin MCP & HTTP server
        try {
            val server = ReviewHubServer(store, preferredPort = 49182, workspacePath = project.basePath)
            server.diagnosticsProvider = { _, path, minSev ->
                getDiagnostics(path, minSev)
            }
            val port = server.start()
            embeddedServer = server
            client = HubClient("http://127.0.0.1:$port", server.token)
            logger.info("Started native embedded Review Hub MCP server on port $port")
            refresh()
        } catch (e: Exception) {
            logger.warn("Failed to start embedded Review Hub server", e)
        }
    }

    private fun setupStoreListener() {
        store.addChangeListener { ws, relPath ->
            ApplicationManager.getApplication().executeOnPooledThread {
                if (!project.isDisposed) {
                    if (relPath.isNotEmpty()) {
                        val ioFile = File(ws, relPath)
                        val lfs = LocalFileSystem.getInstance()
                        if (ioFile.exists()) {
                            lfs.refreshAndFindFileByIoFile(ioFile)?.refresh(true, false)
                        } else {
                            ioFile.parentFile?.let { parent ->
                                lfs.refreshAndFindFileByIoFile(parent)?.refresh(true, true)
                            }
                        }
                    } else {
                        VirtualFileManager.getInstance().asyncRefresh(null)
                    }
                    refresh()
                }
            }
        }
    }

    fun addChangeListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.forEach {
            try {
                it.invoke()
            } catch (e: Exception) {
                logger.warn("Error in change listener", e)
            }
        }
    }

    private fun startPolling() {
        pollingTimer?.cancel()
        pollingTimer = Timer("ReviewHubPolling", true).apply {
            scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    if (project.isDisposed) {
                        cancel()
                        return
                    }

                    if (isLocalStore) {
                        return
                    }

                    // Check if hub.json has been updated, deleted, or primary server stopped
                    val hubFile = getHubJsonFile()
                    val currentMtime = hubFile?.lastModified() ?: 0L
                    val hubUpdated = hubFile != null && currentMtime > lastHubJsonTime
                    val serverDown = client == null || hubFile == null || !client!!.healthCheck()

                    if (serverDown || hubUpdated) {
                        client = null
                        connect()
                    } else {
                        refresh()
                    }
                }
            }, 2000, 3000)
        }
    }

    fun connect(): Boolean {
        if (embeddedServer != null && client != null && client!!.healthCheck()) {
            return true
        }

        val entry = readHubEntry()
        if (entry != null) {
            val candidate = HubClient(entry.url, entry.token)
            if (candidate.healthCheck()) {
                client = candidate
                logger.info("Connected to Review Hub at ${entry.url}")
                refresh()
                return true
            }
        }

        if (embeddedServer == null) {
            try {
                val server = ReviewHubServer(store, preferredPort = 49182, workspacePath = project.basePath)
                val port = server.start()
                embeddedServer = server
                client = HubClient("http://127.0.0.1:$port", server.token)
                logger.info("Started fallback embedded Review Hub MCP server on port $port")
                refresh()
                return true
            } catch (e: Exception) {
                logger.warn("Failed to start fallback embedded Review Hub server", e)
            }
        }

        return false
    }

    fun refresh() {
        val workspace = project.basePath ?: return
        try {
            val newChanges = if (isLocalStore) {
                store.listChanges(workspace)
            } else {
                val c = client ?: return
                c.listChanges(workspace)
            }
            if (newChanges != changes) {
                val previousPendingPaths = pendingByNormPath.keys
                changes = newChanges
                val currentPending = newChanges.filter { it.status != "resolved" }
                pendingByNormPath = currentPending.associateBy { PathUtil.normalizePathKey(it.path) }
                val newlyAddedPending = currentPending.filter {
                    PathUtil.normalizePathKey(it.path) !in previousPendingPaths
                }

                notifyListeners()
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) {
                        FileStatusManager.getInstance(project).fileStatusesChanged()
                        ProjectView.getInstance(project).refresh()

                        // Update tool window badge
                        val toolWindowManager = ToolWindowManager.getInstance(project)
                        val toolWindow = toolWindowManager.getToolWindow("Review Hub")
                        if (toolWindow != null) {
                            if (currentPending.isNotEmpty()) {
                                toolWindow.stripeTitle = "Review Hub (${currentPending.size})"
                                if (newlyAddedPending.isNotEmpty() && !toolWindow.isVisible) {
                                    toolWindow.show()
                                }
                            } else {
                                toolWindow.stripeTitle = "Review Hub"
                            }
                        }

                        // Update inlays in all open editors
                        val fileEditorManager = FileEditorManager.getInstance(project)
                        for (editor in fileEditorManager.allEditors) {
                            if (editor is TextEditor) {
                                val vf = editor.file
                                if (vf != null) {
                                    val rPath = PathUtil.toRelativePath(project, vf)
                                    if (rPath != null) {
                                        ReviewHubInlineReview.updateInlays(project, editor.editor, rPath)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            logger.debug("Failed to refresh changes from Review Hub", e)
            val c = client
            if (!isLocalStore && c != null && !c.healthCheck()) {
                client = null
                notifyListeners()
            }
        }
    }

    fun getChangeSet(changeId: String, workspace: String? = project.basePath): ChangeSet? {
        return if (isLocalStore) {
            store.getChange(changeId, workspace)
        } else {
            client?.getChange(changeId, workspace)
        }
    }

    fun acceptChange(
        changeId: String? = null,
        workspace: String? = project.basePath,
        path: String? = null,
        hunkIds: List<String>? = null,
        customContent: String? = null
    ): DecideResult? {
        return if (isLocalStore) {
            val res = store.accept(changeId, workspace, path, hunkIds, customContent)
            refresh()
            res
        } else {
            val res = client?.accept(changeId, workspace, path, hunkIds, customContent)
            refresh()
            res
        }
    }

    fun rejectChange(
        changeId: String? = null,
        workspace: String? = project.basePath,
        path: String? = null,
        hunkIds: List<String>? = null,
        reviewNote: String? = null
    ): DecideResult? {
        return if (isLocalStore) {
            val res = store.reject(changeId, workspace, path, hunkIds, reviewNote)
            refresh()
            res
        } else {
            val res = client?.reject(changeId, workspace, path, hunkIds, reviewNote)
            refresh()
            res
        }
    }

    fun getDiagnostics(relPath: String, minSeverity: String = "ERROR"): List<EditorDiagnostic> {
        val basePath = project.basePath ?: return emptyList()
        val absPath = if (File(relPath).isAbsolute) relPath else File(basePath, relPath).absolutePath
        val virtualFile = LocalFileSystem.getInstance().findFileByPath(absPath) ?: return emptyList()
        val doc = FileDocumentManager.getInstance().getDocument(virtualFile) ?: return emptyList()

        val results = mutableListOf<EditorDiagnostic>()
        ApplicationManager.getApplication().runReadAction {
            val markup = com.intellij.openapi.editor.impl.DocumentMarkupModel.forDocument(doc, project, false)
            if (markup != null) {
                for (highlighter in markup.allHighlighters) {
                    val info = com.intellij.codeInsight.daemon.impl.HighlightInfo.fromRangeHighlighter(highlighter) ?: continue
                    val sev = info.severity.name
                    if (minSeverity.equals("ERROR", ignoreCase = true) && !sev.equals("ERROR", ignoreCase = true)) {
                        continue
                    }
                    val line = doc.getLineNumber(info.actualStartOffset) + 1
                    val col = info.actualStartOffset - doc.getLineStartOffset(line - 1) + 1
                    val msg = info.description ?: ""
                    results.add(EditorDiagnostic(line, col, sev, msg))
                }
            }
        }
        return results
    }

    fun createCheckpoint(workspace: String = project.basePath ?: "", name: String = "Checkpoint"): CheckpointInfo {
        val res = store.setCheckpoint(workspace, name)
        refresh()
        return res
    }

    fun listCheckpoints(workspace: String = project.basePath ?: ""): List<CheckpointInfo> {
        return store.listCheckpoints(workspace)
    }

    fun rollbackToCheckpoint(workspace: String = project.basePath ?: "", checkpointId: String? = null): List<String> {
        val res = store.rollbackToCheckpoint(workspace, checkpointId)
        refresh()
        return res
    }

    fun acceptAll() {
        val workspace = project.basePath ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            acceptChange(workspace = workspace)
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    ReviewHubInlineReview.reloadAllOpenReviewEditors(project)
                    VirtualFileManager.getInstance().asyncRefresh(null)
                }
            }
        }
    }

    fun rejectAll() {
        val workspace = project.basePath ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            rejectChange(workspace = workspace)
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    ReviewHubInlineReview.reloadAllOpenReviewEditors(project)
                    VirtualFileManager.getInstance().asyncRefresh(null)
                }
            }
        }
    }

    fun setCheckpoint(workspace: String = project.basePath ?: ""): Boolean {
        if (workspace.isEmpty()) return false
        return if (isLocalStore) {
            store.setCheckpoint(workspace)
            refresh()
            true
        } else {
            val ok = client?.setCheckpoint(workspace) == true
            refresh()
            ok
        }
    }

    fun clearCheckpoint(workspace: String = project.basePath ?: ""): Boolean {
        if (workspace.isEmpty()) return false
        return if (isLocalStore) {
            val ok = store.clearCheckpoint(workspace)
            refresh()
            ok
        } else {
            val ok = client?.clearCheckpoint(workspace) == true
            refresh()
            ok
        }
    }

    fun rollbackCheckpoint(workspace: String = project.basePath ?: ""): List<String> {
        if (workspace.isEmpty()) return emptyList()
        return if (isLocalStore) {
            val restored = store.rollbackToCheckpoint(workspace)
            refresh()
            restored
        } else {
            val restored = client?.rollbackCheckpoint(workspace) ?: emptyList()
            refresh()
            restored
        }
    }

    fun findChange(relPath: String): ChangeSummary? {
        val map = pendingByNormPath
        if (map.isEmpty()) return null
        return map[PathUtil.normalizePathKey(relPath)]
    }

    fun isPending(path: String): Boolean {
        return findChange(path) != null
    }

    private fun getHubJsonFile(): File? {
        val hubJson = ReviewHubPaths.getHubJsonFile()
        return if (hubJson.exists()) hubJson else null
    }

    private fun readHubEntry(): HubEntry? {
        val hubJson = getHubJsonFile() ?: return null
        return try {
            lastHubJsonTime = hubJson.lastModified()
            json.decodeFromString<HubEntry>(hubJson.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            logger.warn("Failed to parse hub.json", e)
            null
        }
    }

    override fun dispose() {
        pollingTimer?.cancel()
        pollingTimer = null
        listeners.clear()
        embeddedServer?.stop()
        embeddedServer = null
        client = null
    }
}
