package ai.opencode.ide.jetbrains

import ai.opencode.ide.jetbrains.api.ApiProtocol
import ai.opencode.ide.jetbrains.api.OpenCodeApiClient
import ai.opencode.ide.jetbrains.api.SseEventListener
import ai.opencode.ide.jetbrains.api.models.*
import ai.opencode.ide.jetbrains.diff.DiffViewerService
import ai.opencode.ide.jetbrains.ketraterm.KetraTermBridge
import ai.opencode.ide.jetbrains.session.SessionManager
import ai.opencode.ide.jetbrains.session.TurnSnapshot
import ai.opencode.ide.jetbrains.terminal.OpenCodeTerminalFileEditor
import ai.opencode.ide.jetbrains.terminal.OpenCodeTerminalFileEditorProvider
import ai.opencode.ide.jetbrains.terminal.OpenCodeTerminalLinkFilter
import ai.opencode.ide.jetbrains.terminal.OpenCodeTerminalVirtualFile
import ai.opencode.ide.jetbrains.ui.OpenCodeConnectDialog
import ai.opencode.ide.jetbrains.util.CompletionSpeechService
import ai.opencode.ide.jetbrains.util.CompletionSpeaker
import ai.opencode.ide.jetbrains.util.OpenCodeWindowLayout
import ai.opencode.ide.jetbrains.util.PathUtil
import ai.opencode.ide.jetbrains.util.PortFinder
import ai.opencode.ide.jetbrains.util.ProcessAuthDetector
import ai.opencode.ide.jetbrains.web.OpenCodeWebVirtualFile
import ai.opencode.ide.jetbrains.web.WebModeSupport

import com.google.gson.JsonElement
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.OSProcessHandler
import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.ui.SystemNotifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil

import org.jetbrains.plugins.terminal.TerminalView

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Service(Service.Level.PROJECT)
class OpenCodeService(private val project: Project) : Disposable {

    private val logger = Logger.getInstance(OpenCodeService::class.java)

    private enum class ConnectionMode { NONE, TERMINAL, WEB, REMOTE }

    /** How the embedded terminal should launch or attach to OpenCode. */
    private enum class TerminalLaunch { LEGACY, V2_START_TUI, V2_ATTACH_TUI, V2_SERVE_ONLY }

    companion object {
        private const val OPEN_CODE_TAB_PREFIX = "OpenCode"
        private const val RETRY_INTERVAL_MS = 5000L
        private const val BARRIER_TIMEOUT_MS = 2000L
        internal var DEBOUNCE_MS = 1500L
        private const val MAX_PENDING_DIFF_ENTRIES = 500
        private const val MAX_PENDING_DIFF_CHARS = 32L * 1024 * 1024
        private const val COMPLETION_SETTLE_MS = 1000L
        private const val COMPLETION_RECHECK_MS = 1000L
        private const val MAX_COMPLETION_CHECKS = 3600
        private const val MIN_ANNOUNCE_INTERVAL_MS = 8000L
        private const val COMPLETION_QUIET_MS = 3000L
        private const val MAX_RESOLVED_TAIL_IDS = 64
        private const val COMPLETION_NOTIFICATION_GROUP = "OpenCode Completion"
        private const val COMPLETION_SPEECH_TEXT = "OpenCode Task Completed"
    }

    private var hostname: String = "127.0.0.1"
    private var port: Int? = null
    private var username: String? = null
    private var password: String? = null
    private var apiClient: OpenCodeApiClient? = null
    private var sseListener: SseEventListener? = null
    private val isConnected = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private var lastMode: ConnectionMode = ConnectionMode.NONE
    private var wasEverConnected = false
    private var remoteReconnectFailures = 0
    private var remoteReconnectDialogShown = false

    private var terminalVirtualFile: OpenCodeTerminalVirtualFile? = null
    private var terminalEditor: OpenCodeTerminalFileEditor? = null
    private var webVirtualFile: OpenCodeWebVirtualFile? = null
    @Volatile private var lastServerProtocol: ApiProtocol? = null
    @Volatile private var cachedCliProtocol: ApiProtocol? = null
    private val warnedUnsupportedPaste = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    // V2 execution/message events may omit their location; cache session ownership by ID
    // so a shared remote server's events for another project cannot drive this project.
    private val v2SessionOwnership = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val v2ChildSessions = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private val connectionListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private var connectionManagerTask: ScheduledFuture<*>? = null
    @Volatile private var lastIdleNotification: Notification? = null
    
    // Turn state: keyed by sessionId
    private val turnMessageIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val turnPendingPayloads = java.util.concurrent.ConcurrentHashMap<String, List<FileDiff>>()
    private val turnSnapshots = java.util.concurrent.ConcurrentHashMap<String, TurnSnapshot>()
    private val turnIdleWaiting = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val turnBarrierTasks = java.util.concurrent.ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val turnLastTriggerTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val pendingCompletionTasks = java.util.concurrent.ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val announcedCompletionKeys = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val completionEpoch = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val currentTurnMessageKeys = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lastAnnouncementAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastSettledMessageIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val gatingMarkerLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lastActivityAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val resolvedCompletionTailIds = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    // Stable per-turn key for completion dedup. Incremented when a new turn starts (busy event)
    // or a fresh assistant message id arrives so duplicate idle events for an already resolved
    // turn map to the same key and are ignored immediately.
    private val completionTurnSeqs = java.util.concurrent.ConcurrentHashMap<String, AtomicLong>()
    private var completionSpeakerOverride: CompletionSpeaker? = null

    val sessionManager: SessionManager get() = _sessionManager ?: project.service()
    private val diffViewerService: DiffViewerService get() = _diffViewerService ?: project.service()

    // Test hooks
    private var _sessionManager: SessionManager? = null
    private var _diffViewerService: DiffViewerService? = null

    internal fun setTestDeps(sm: SessionManager, dvs: DiffViewerService, client: OpenCodeApiClient) {
        _sessionManager = sm
        _diffViewerService = dvs
        apiClient = client
        completionSpeakerOverride?.dispose()
        completionSpeakerOverride = CompletionSpeaker(enabled = false)
        // The test framework reuses the light project and its service instance across test
        // methods, so reset turn and completion state to keep tests isolated.
        turnMessageIds.clear()
        turnPendingPayloads.clear()
        turnSnapshots.clear()
        turnIdleWaiting.clear()
        turnBarrierTasks.values.forEach { it.cancel(false) }
        turnBarrierTasks.clear()
        turnLastTriggerTimes.clear()
        pendingCompletionTasks.values.forEach { it.cancel(false) }
        pendingCompletionTasks.clear()
        announcedCompletionKeys.clear()
        completionEpoch.clear()
        currentTurnMessageKeys.clear()
        lastAnnouncementAt.clear()
        lastSettledMessageIds.clear()
        lastActivityAt.clear()
        resolvedCompletionTailIds.clear()
        completionTurnSeqs.clear()
        gatingMarkerLogged.set(false)
    }

    /** Test hook: true while a completion re-check task is scheduled for the session. */
    internal fun hasPendingCompletionTask(sessionId: String): Boolean =
        pendingCompletionTasks.containsKey(sessionId)
    
    internal var invokeLater: (Runnable) -> Unit = { 
        ApplicationManager.getApplication().invokeLater(it) 
    }

    /** Test hook invoked when completion is announced, before any UI notification is dispatched. */
    internal var onCompletionAnnounced: ((String, TurnSnapshot?, Long?) -> Unit)? = null

    // ==================== Public API ====================

    fun focusOrCreateTerminal(interactive: Boolean = false) {
        val uiOpen = hasTerminalUI()
        val running = port?.let { PortFinder.isOpenCodeRunningOnPort(it, hostname, username, password) } ?: false
        if (isConnected.get() && !running) isConnected.set(false)
        
        when {
            isConnected.get() && uiOpen -> if (interactive) focusTerminalUI()
            interactive && port != null -> showReconnectOrNewDialog(running)
            !interactive && running && port != null -> restoreUiForMode()
            !interactive && !running && port != null -> showDisconnectedDialog(false)
            else -> showConnectionDialog()
        }
    }

    fun hasTerminalUI(): Boolean {
        if (KetraTermBridge.hasSession(this)) return true
        val tf = terminalVirtualFile
        if (tf != null && FileEditorManager.getInstance(project).openFiles.contains(tf)) return true
        val wf = webVirtualFile
        if (wf != null && FileEditorManager.getInstance(project).openFiles.contains(wf)) return true
        return false
    }
    
    private fun showDisconnectedDialog(interactive: Boolean) {
        if (!interactive || lastMode == ConnectionMode.NONE) return
        ApplicationManager.getApplication().invokeLater {
            val res = Messages.showYesNoCancelDialog(
                project,
                "Server at $hostname:$port not running. Restart?",
                "OpenCode",
                "Restart",
                "New",
                "Cancel",
                Messages.getWarningIcon()
            )
            if (res == Messages.YES) restartServer(lastMode)
            else if (res == Messages.NO) {
                disconnectAndReset()
                showConnectionDialog()
            }
        }
    }

    fun focusOrCreateTerminalAndPaste(text: String) {
        if (text.isBlank() || project.isDisposed) return
        if (apiClient == null && terminalEditor == null) { ApplicationManager.getApplication().invokeLater { Messages.showInfoMessage(project, "OpenCode not running.", "OpenCode") }; return }
        val protocol = apiClient?.cachedProtocolOrNull() ?: lastServerProtocol
        if (protocol == ApiProtocol.V2 && lastMode != ConnectionMode.TERMINAL) {
            // V2 has no public prompt-append API and Web/remote modes have no IDE-owned TUI
            // terminal, so fail honestly instead of silently dropping or auto-submitting text.
            if (warnedUnsupportedPaste.add(lastMode.name)) {
                sendNotification(
                    "OpenCode",
                    "Sending file references is not supported for OpenCode V2 ${lastMode.name.lowercase()} connections yet. Use the OpenCode terminal tab.",
                    NotificationType.WARNING,
                    replacePrevious = true
                )
            }
            logger.warn("[Paste] Not supported for OpenCode V2 mode=$lastMode")
            return
        }
        schedulePasteAttempt(text, 20, 100L)
        ApplicationManager.getApplication().invokeLater { focusTerminalUI() }
    }

    fun pasteToTerminal(text: String): Boolean {
        if (KetraTermBridge.paste(this, text)) return true
        if (text.isBlank()) return false
        val protocol = apiClient?.cachedProtocolOrNull() ?: lastServerProtocol
        if (protocol == ApiProtocol.V2) {
            if (lastMode != ConnectionMode.TERMINAL) return false
            if (!isConnected.get()) return false
            val connector = terminalEditor?.terminalWidget?.processTtyConnector ?: return false
            return try {
                // Write to the embedded TUI's tty as keystrokes: inserts into the prompt
                // without pressing Enter, matching V1's "append prompt" semantics.
                connector.write(text)
                true
            } catch (e: Exception) {
                logger.warn("[Paste] Terminal insertion failed: ${e.message}")
                false
            }
        }
        apiClient?.let { client -> 
            AppExecutorUtil.getAppExecutorService().submit { 
                try { 
                    if (!client.tuiAppendPrompt(text)) logger.warn("[Paste] API failed to append prompt")
                } catch (e: Exception) { 
                    logger.warn("[Paste] API error: ${e.message}") 
                } 
            }
            return true 
        }
        return false
    }

    fun addConnectionListener(listener: (Boolean) -> Unit) {
        connectionListeners.add(listener); listener(isConnected.get())
    }

    fun removeConnectionListener(listener: (Boolean) -> Unit) { connectionListeners.remove(listener) }

    fun onTerminalDisposed() {
        if (isConnected.get() || port != null) {
            logger.info("[OpenCode] Terminal disposed (timeout or closed). Resetting connection state.")
            disconnectAndReset()
        }
    }

    // ==================== Event Handling & Barrier ====================

    private fun handleEvent(event: OpenCodeEvent) {
        if (lastServerProtocol == ApiProtocol.V2) {
            val sessionId = eventSessionId(event)
            if (sessionId != null) {
                if (!belongsToThisProject(sessionId)) {
                    logger.debug("[OpenCode] Ignoring V2 event ${event.type} for another project session $sessionId")
                    return
                }
                if (v2ChildSessions[sessionId] == true) {
                    // Sub-agent child sessions share this project but must not drive the
                    // project-level turn snapshot lifecycle. Keep their activity timestamp
                    // so the parent's completion quiet-window still includes child work.
                    lastActivityAt[sessionId] = System.currentTimeMillis()
                    logger.debug("[OpenCode] Keeping child-session activity only: ${event.type} ($sessionId)")
                    return
                }
            }
        }
        // V2 streams many fine-grained events (text deltas, tool progress, etc.) that are not
        // needed by the IDE integration; do not flood the log with unknown/verbose events.
        if (event !is MessagePartUpdatedEvent && event !is UnknownEvent) logger.info("[OpenCode] SSE: ${event.type}")
        when (event) {
            is SessionStatusEvent -> {
                val sId = event.properties.sessionID
                lastActivityAt[sId] = System.currentTimeMillis()
                val status = event.properties.status
                if (status.isBusy()) {
                    cancelCompletionAnnouncement(sId)
                    val started = sessionManager.onTurnStart()
                    if (started) clearTurnState(sId)
                } else if (status.isIdle()) {
                    // Capture snapshot BEFORE attempting barrier
                    val snapshot = sessionManager.onTurnEnd()
                    if (snapshot != null) {
                        turnSnapshots[sId] = snapshot
                        logger.info("[OpenCode] Turn #${snapshot.turnNumber} snapshot captured")
                    }
                    scheduleCompletionAnnouncement(sId, snapshot)
                    turnIdleWaiting[sId] = true
                    attemptBarrierTrigger(sId)
                }
            }
            is SessionIdleEvent -> {
                val sId = event.properties.sessionID
                lastActivityAt[sId] = System.currentTimeMillis()
                val snapshot = sessionManager.onTurnEnd()
                if (snapshot != null) {
                    turnSnapshots[sId] = snapshot
                    logger.info("[OpenCode] Turn #${snapshot.turnNumber} snapshot captured (via idle event)")
                }
                scheduleCompletionAnnouncement(sId, snapshot)
                turnIdleWaiting[sId] = true
                attemptBarrierTrigger(sId)
            }
            is FileEditedEvent -> sessionManager.onFileEdited(event.properties.file)
            is MessageUpdatedEvent -> {
                val info = event.properties.info
                info.sessionID?.let { lastActivityAt[it] = System.currentTimeMillis() }
                if (info.role == null || info.role == "assistant") {
                    recordTurnMessageId(info.sessionID, info.id)
                }
            }
            is MessagePartUpdatedEvent -> extractPartMessageInfo(event.properties.part)?.let { 
                recordTurnMessageId(it.sessionId, it.messageId) 
            }
            is CommandExecutedEvent -> recordTurnMessageId(event.properties.sessionID, event.properties.messageID)
            is SessionDiffEvent -> if (event.properties.diff.isNotEmpty()) {
                storePendingPayload(event.properties.sessionID, event.properties.diff)
                attemptBarrierTrigger(event.properties.sessionID)
            }
            else -> {}
        }
    }

    private fun eventSessionId(event: OpenCodeEvent): String? = when (event) {
        is SessionStatusEvent -> event.properties.sessionID
        is SessionIdleEvent -> event.properties.sessionID
        is SessionUpdatedEvent -> event.properties.info.id
        is MessageUpdatedEvent -> event.properties.info.sessionID
        is MessagePartUpdatedEvent -> extractPartMessageInfo(event.properties.part)?.sessionId
        is CommandExecutedEvent -> event.properties.sessionID
        is SessionDiffEvent -> event.properties.sessionID
        else -> null
    }

    private fun belongsToThisProject(sessionId: String): Boolean {
        v2SessionOwnership[sessionId]?.let { return it }
        val client = apiClient ?: return true
        val directory = project.basePath ?: return true
        val session = try {
            client.getSession(sessionId, directory)
        } catch (e: Exception) {
            logger.warn("[OpenCode] Could not verify V2 session $sessionId ownership: ${e.message}")
            return false
        }
        // If the session cannot be resolved yet, do not guess; execution events for newly created
        // sessions may arrive in the same tick before the row is readable. Treat unknown as
        // not-owned only after a definitive answer; here a null response is cached as false.
        val owned = session != null && normalizeProjectPath(session.directory) == normalizeProjectPath(directory)
        if (v2SessionOwnership.size > 500) {
            v2SessionOwnership.clear()
            v2ChildSessions.clear()
        }
        v2SessionOwnership[sessionId] = owned
        v2ChildSessions[sessionId] = session?.parentID != null
        if (!owned) logger.info("[OpenCode] Ignoring V2 session $sessionId from another project (${session?.directory})")
        return owned
    }

    private fun normalizeProjectPath(path: String): String = path.trimEnd('/').ifEmpty { "/" }

    private fun storePendingPayload(sessionId: String, diffs: List<FileDiff>) {
        val chars = diffs.sumOf { it.before.length.toLong() + it.after.length.toLong() }
        if (diffs.size > MAX_PENDING_DIFF_ENTRIES || chars > MAX_PENDING_DIFF_CHARS) {
            logger.warn("[OpenCode] Dropping session.diff payload for $sessionId: ${diffs.size} files / ${chars / (1024 * 1024)}MB exceeds ${MAX_PENDING_DIFF_ENTRIES} files / ${MAX_PENDING_DIFF_CHARS / (1024 * 1024)}MB")
            turnPendingPayloads.remove(sessionId)
            return
        }
        turnPendingPayloads[sessionId] = diffs
    }

    private fun clearTurnState(sessionId: String) {
        cancelCompletionAnnouncement(sessionId)
        val oldSnapshot = turnSnapshots.remove(sessionId)
        turnMessageIds.remove(sessionId)
        turnPendingPayloads.remove(sessionId)
        turnIdleWaiting.remove(sessionId)
        turnBarrierTasks.remove(sessionId)?.cancel(false)
        turnLastTriggerTimes.remove(sessionId)
        bumpCompletionTurn(sessionId)
        currentTurnMessageKeys.remove(sessionId)
        lastSettledMessageIds.remove(sessionId)
        
        if (oldSnapshot != null) {
            logger.info("[OpenCode] Turn state cleared (was Turn #${oldSnapshot.turnNumber})")
        } else {
            logger.info("[OpenCode] Turn state cleared (no previous snapshot)")
        }
    }

    private fun recordTurnMessageId(sessionId: String, messageId: String) {
        lastActivityAt[sessionId] = System.currentTimeMillis()
        val previous = currentTurnMessageKeys[sessionId]
        // A fresh unresolved message id starts a new turn when the busy event was missed (or a
        // later assistant step). Resolved ids belong to earlier turns and must not bump the key.
        if (previous != messageId && !isTailResolved(sessionId, messageId)) {
            bumpCompletionTurn(sessionId)
        }
        currentTurnMessageKeys[sessionId] = messageId
        if (turnMessageIds.containsKey(sessionId)) return
        turnMessageIds[sessionId] = messageId
        val turnNum = turnSnapshots[sessionId]?.turnNumber ?: sessionManager.getCurrentTurnNumber()
        logger.info("[OpenCode] Turn #$turnNum MessageID: $messageId")
        attemptBarrierTrigger(sessionId)
    }

    private fun attemptBarrierTrigger(sessionId: String) {
        val ready = turnIdleWaiting[sessionId] == true
        val hasId = turnMessageIds.containsKey(sessionId)
        val hasPayload = turnPendingPayloads.containsKey(sessionId)
        val snapshot = turnSnapshots[sessionId]
        
        logger.debug("[OpenCode] Barrier check: ready=$ready, hasId=$hasId, hasPayload=$hasPayload, hasSnapshot=${snapshot != null}")
        
        if (ready && (hasId || hasPayload)) {
            turnIdleWaiting[sessionId] = false
            turnBarrierTasks.remove(sessionId)?.cancel(false)
            if (snapshot != null) {
                logger.info("[OpenCode] Turn #${snapshot.turnNumber} Barrier triggered → fetching diffs")
                triggerDiffFetch(sessionId, snapshot)
            } else {
                logger.warn("[OpenCode] Barrier triggered but no snapshot available!")
            }
        } else if (ready) {
            scheduleBarrierTimeout(sessionId)
        }
    }

    private fun scheduleBarrierTimeout(sessionId: String) {
        if (turnBarrierTasks.containsKey(sessionId)) return
        val turnNum = turnSnapshots[sessionId]?.turnNumber ?: "?"
        logger.debug("[OpenCode] Turn #$turnNum Barrier timeout scheduled (${BARRIER_TIMEOUT_MS}ms)")
        val task = AppExecutorUtil.getAppScheduledExecutorService().schedule({
            val snapshot = turnSnapshots[sessionId]
            if (turnIdleWaiting[sessionId] == true && snapshot != null) {
                logger.warn("[OpenCode] Turn #${snapshot.turnNumber} Barrier timeout → forcing diff fetch")
                turnIdleWaiting[sessionId] = false
                triggerDiffFetch(sessionId, snapshot)
            }
            turnBarrierTasks.remove(sessionId)
        }, BARRIER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        turnBarrierTasks[sessionId] = task
    }

    private fun triggerDiffFetch(sessionId: String, snapshot: TurnSnapshot) {
        val now = System.currentTimeMillis()
        if (now - (turnLastTriggerTimes[sessionId] ?: 0) < DEBOUNCE_MS) {
            logger.debug("[OpenCode] Turn #${snapshot.turnNumber} Debounced (too soon)")
            return
        }
        turnLastTriggerTimes[sessionId] = now
        fetchAndShowDiffs(sessionId, snapshot)
    }

    private fun forceVfsRefresh(diffs: List<FileDiff>) {
        if (diffs.isEmpty()) return
        try {
            val files = diffs.mapNotNull { diff -> 
                PathUtil.resolveProjectPath(project, diff.file)?.let { 
                    val ioFile = java.io.File(it)
                    // If file is deleted, we must refresh the parent directory to detect deletion
                    if (!ioFile.exists()) ioFile.parentFile else ioFile
                } 
            }
            if (files.isNotEmpty()) {
                logger.info("[OpenCode] Forcing VFS refresh for ${files.size} paths: ${files.map { it.absolutePath }}")
                com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshIoFiles(files, false, false, null)
            }
        } catch (e: Exception) {
            logger.debug("[OpenCode] VFS refresh skipped: ${e.message}")
        }
    }

    private fun fetchAndShowDiffs(sessionId: String, snapshot: TurnSnapshot) {
        val client = apiClient ?: return
        val path = project.basePath ?: return
        val messageId = turnMessageIds[sessionId]
        val payload = turnPendingPayloads[sessionId]
        
        logger.info("[OpenCode] Turn #${snapshot.turnNumber} fetchAndShowDiffs: messageId=$messageId, payloadSize=${payload?.size ?: 0}")
        
        AppExecutorUtil.getAppExecutorService().submit {
            try {
                var diffs: List<FileDiff> = emptyList()
                
                // Priority 1: Fetch by messageId (most accurate)
                if (messageId != null) {
                    logger.info("[OpenCode] Turn #${snapshot.turnNumber} Fetching diffs for messageId: $messageId")
                    diffs = client.getSessionDiff(sessionId, path, messageId)
                    logger.info("[OpenCode] Turn #${snapshot.turnNumber} Server returned ${diffs.size} diffs: ${diffs.map { "${it.file}(+${it.additions}/-${it.deletions})" }}")
                }
                
                // Priority 2: Use cached SSE payload
                if (diffs.isEmpty() && payload != null) {
                    logger.info("[OpenCode] Turn #${snapshot.turnNumber} Using SSE payload (${payload.size} files): ${payload.map { it.file }}")
                    diffs = payload
                }
                
                // Priority 3: Fallback to session summary (last resort)
                if (diffs.isEmpty() && messageId == null) {
                    logger.warn("[OpenCode] Turn #${snapshot.turnNumber} No messageId or payload, trying session summary")
                    client.getSession(sessionId, path)?.summary?.diffs?.let { diffs = it }
                }
                
                // 1. Force VFS refresh for Server files and Known files BEFORE processing
                // This ensures we catch deletions of files that Server missed but AI previously touched.
                // We rely on Server Authoritative logic: if Server missed a file and we have no history of it, we skip it.
                val serverFiles = diffs.map { it.file }
                val knownFiles = sessionManager.getKnownFilePaths()
                val filesToRefresh = (serverFiles + knownFiles).distinct()
                
                if (filesToRefresh.isNotEmpty()) {
                    // Create dummy FileDiffs just to pass the filename
                    forceVfsRefresh(filesToRefresh.map { FileDiff(it, "", "", 0, 0) })
                }
                
                // Capture any late VFS events triggered by the refresh
                val lateVfsEvents = sessionManager.getLiveVfsChangedFiles()
                val lateAiCreatedFiles = sessionManager.getLiveAiCreatedFiles()

                // Process using the snapshot via SessionManager (centralized logic)
                // Pass late VFS events to help with affinity checks
                val entries = sessionManager.getProcessedDiffs(diffs, snapshot, lateVfsEvents, lateAiCreatedFiles)
                
                if (entries.isNotEmpty()) {
                    sessionManager.updateKnownState(entries.map { it.file })
                    
                    logger.info("[OpenCode] Turn #${snapshot.turnNumber} Showing ${entries.size} diffs")
                    invokeLater {
                        if (!project.isDisposed) diffViewerService.showMultiFileDiff(entries)
                    }
                } else {
                    logger.info("[OpenCode] Turn #${snapshot.turnNumber} No diffs to show after processing.")
                }
            } catch (e: Exception) {
                logger.error("[OpenCode] Turn #${snapshot.turnNumber} Diff fetch error", e)
            } finally {
                turnPendingPayloads.remove(sessionId)
                // clearTurnState only runs on the next onTurnStart of the same session, so a finished or
                // abandoned session would otherwise keep its TurnSnapshot (full-file texts) and barrier
                // task pinned for the lifetime of the process.
                turnSnapshots.remove(sessionId, snapshot)
                if (messageId != null) turnMessageIds.remove(sessionId, messageId)
                turnIdleWaiting.remove(sessionId)
                turnLastTriggerTimes.remove(sessionId)
                turnBarrierTasks.remove(sessionId)?.cancel(false)
                logger.info("[OpenCode] Turn state released for $sessionId (snapshots=${turnSnapshots.size}, payloads=${turnPendingPayloads.size})")
            }
        }
    }
    
    // createSyntheticDiff removed - logic moved to SessionManager


    // ==================== Lifecycle & Connection ====================

    private fun initializeApiClient(host: String, port: Int) {
        val apiHost = if (host == "0.0.0.0") "127.0.0.1" else host
        val client = OpenCodeApiClient(apiHost, port, username, password)
        lastServerProtocol?.let { client.seedProtocol(it) }
        apiClient = client
    }

    private fun startConnectionManager() {
        if (connectionManagerTask?.isDone == false || port == null || apiClient == null) return
        connectionManagerTask = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({ if (!project.isDisposed) tryConnect() }, 0, RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun tryConnect() {
        if (isConnected.get() || !isConnecting.compareAndSet(false, true)) return
        try {
            apiClient?.let {
                if (it.checkHealth(project.basePath!!)) {
                    remoteReconnectFailures = 0
                    wasEverConnected = true
                    it.cachedProtocolOrNull()?.let { protocol -> lastServerProtocol = protocol }
                    connectToSse()
                } else {
                    handleConnectionFailure()
                }
            }
        } catch (_: Exception) {
            handleConnectionFailure()
        } finally {
            isConnecting.set(false)
        }
    }

    private fun handleConnectionFailure() {
        if (lastMode == ConnectionMode.NONE || !wasEverConnected) return
        if (++remoteReconnectFailures >= 2 && !remoteReconnectDialogShown) { remoteReconnectDialogShown = true; showRemoteReconnectDialog() }
    }

    private fun showRemoteReconnectDialog() {
        ApplicationManager.getApplication().invokeLater { if (isConnected.get()) return@invokeLater; if (Messages.showYesNoCancelDialog(project, "Connection lost. Reconnect?", "OpenCode", "Reconnect", "New", "Cancel", Messages.getWarningIcon()) == Messages.NO) { disconnectAndReset(); showConnectionDialog() } }
    }

    private fun connectToSse() {
        sseListener?.disconnect()
        apiClient?.let { client ->
            sseListener = client.createEventListener(project.basePath!!, { handleEvent(it) }, { updateConnectionState(false) }, { updateConnectionState(true) }, { updateConnectionState(false) }).apply { connect() }
            client.cachedProtocolOrNull()?.let { protocol -> lastServerProtocol = protocol }
        }
    }

    private fun updateConnectionState(connected: Boolean) { if (isConnected.getAndSet(connected) != connected) connectionListeners.forEach { it(connected) } }
    private fun bumpCompletionTurn(sessionId: String) {
        completionTurnSeqs.computeIfAbsent(sessionId) { AtomicLong(0) }.incrementAndGet()
    }

    /**
     * Stable once-per-turn announcement key. It changes only when a new turn or fresh assistant
     * message starts, so a duplicate idle event for an already resolved turn maps to the same
     * key and returns immediately instead of spinning a re-check loop.
     */
    private fun completionKey(sessionId: String): String =
        "turn:${completionTurnSeqs[sessionId]?.get() ?: 0L}"

    private fun scheduleCompletionAnnouncement(
        sessionId: String,
        snapshot: TurnSnapshot?,
        attempt: Int = 0,
        delayOverrideMs: Long? = null
    ) {
        val key = completionKey(sessionId)
        if (announcedCompletionKeys[sessionId] == key) return
        val epoch = completionEpoch[sessionId] ?: 0L
        val delayMs = delayOverrideMs ?: if (attempt == 0) COMPLETION_SETTLE_MS else COMPLETION_RECHECK_MS
        pendingCompletionTasks.remove(sessionId)?.cancel(false)
        pendingCompletionTasks[sessionId] = AppExecutorUtil.getAppScheduledExecutorService().schedule({
            pendingCompletionTasks.remove(sessionId)
            if (project.isDisposed) return@schedule
            if ((completionEpoch[sessionId] ?: 0L) != epoch) {
                logger.info("[OpenCode] Completion announcement superseded for $sessionId")
                return@schedule
            }
            if (announcedCompletionKeys[sessionId] == key) return@schedule
            if (gatingMarkerLogged.compareAndSet(false, true)) {
                logger.info("[OpenCode] Completion gating v20 active (resolved tail + per-turn key + own voice)")
            }
            val tail = readSessionTail(sessionId)
            if (tail != null && tail.aborted) {
                logger.info("[OpenCode] Completion suppressed: ${tail.messageId} was aborted (${tail.errorName})")
                announcedCompletionKeys[sessionId] = key
                markTailResolved(sessionId, tail.messageId)
                lastSettledMessageIds.remove(sessionId)
                return@schedule
            }
            if (isSubAgentSession(sessionId)) {
                logger.info("[OpenCode] Completion suppressed: $sessionId is a sub-agent session")
                announcedCompletionKeys[sessionId] = key
                tail?.let { markTailResolved(sessionId, it.messageId) }
                lastSettledMessageIds.remove(sessionId)
                return@schedule
            }
            if (!isCompletionSettled(sessionId, snapshot, tail)) {
                if (attempt == 0 || attempt % 15 == 0) {
                    logger.info("[OpenCode] Completion deferred (check ${attempt + 1}) for $sessionId")
                }
                if (attempt < MAX_COMPLETION_CHECKS) scheduleCompletionAnnouncement(sessionId, snapshot, attempt + 1)
                return@schedule
            }
            val lastActivity = subtreeLastActivity(sessionId)
            val quietFor = System.currentTimeMillis() - lastActivity
            if (quietFor < COMPLETION_QUIET_MS) {
                if (attempt % 15 == 0) {
                    logger.info("[OpenCode] Completion deferred: only ${quietFor}ms since last activity in the session tree of $sessionId")
                }
                if (attempt < MAX_COMPLETION_CHECKS) scheduleCompletionAnnouncement(sessionId, snapshot, attempt + 1)
                return@schedule
            }
            val currentKey = completionKey(sessionId)
            if (currentKey != key) {
                logger.info("[OpenCode] Completion superseded by a newer message for $sessionId ($key → $currentKey)")
                return@schedule
            }
            val now = System.currentTimeMillis()
            val previousAnnouncementAt = lastAnnouncementAt[sessionId] ?: 0L
            val sinceLastAnnouncement = now - previousAnnouncementAt
            if (sinceLastAnnouncement < MIN_ANNOUNCE_INTERVAL_MS) {
                logger.info("[OpenCode] Completion announcement throttled for $sessionId")
                if (attempt < MAX_COMPLETION_CHECKS) {
                    scheduleCompletionAnnouncement(
                        sessionId,
                        snapshot,
                        attempt + 1,
                        maxOf(COMPLETION_RECHECK_MS, MIN_ANNOUNCE_INTERVAL_MS - sinceLastAnnouncement)
                    )
                }
                return@schedule
            }
            lastAnnouncementAt[sessionId] = now
            announcedCompletionKeys[sessionId] = key
            tail?.let { markTailResolved(sessionId, it.messageId) }
            announceCompletion(sessionId, snapshot, tail?.completedAt)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun markTailResolved(sessionId: String, messageId: String) {
        val ids = resolvedCompletionTailIds.computeIfAbsent(sessionId) {
            java.util.concurrent.ConcurrentHashMap.newKeySet()
        }
        if (ids.size >= MAX_RESOLVED_TAIL_IDS) ids.clear()
        ids.add(messageId)
    }

    private fun isTailResolved(sessionId: String, messageId: String): Boolean =
        resolvedCompletionTailIds[sessionId]?.contains(messageId) == true

    private fun subtreeLastActivity(sessionId: String): Long {
        val own = lastActivityAt[sessionId] ?: 0L
        val client = apiClient ?: return own
        val directory = project.basePath ?: return own
        val sessions = try {
            client.getSessions(directory)
        } catch (e: Exception) {
            return own
        }
        val childrenByParent = sessions.groupBy { it.parentID }
        val subtree = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(sessionId)
        while (queue.isNotEmpty() && subtree.size < 500) {
            val current = queue.removeFirst()
            if (!subtree.add(current)) continue
            childrenByParent[current].orEmpty().forEach { queue.add(it.id) }
        }
        return subtree.maxOf { lastActivityAt[it] ?: 0L }
    }

    private fun isSubAgentSession(sessionId: String): Boolean {
        val client = apiClient ?: return false
        val directory = project.basePath ?: return false
        val session = try {
            client.getSession(sessionId, directory)
        } catch (e: Exception) {
            logger.warn("[OpenCode] Could not resolve session $sessionId: ${e.message}")
            return false
        } ?: return false
        return session.parentID != null
    }

    private fun readSessionTail(sessionId: String): ai.opencode.ide.jetbrains.api.OpenCodeApiClient.SessionTailState? {
        val client = apiClient ?: return null
        val directory = project.basePath ?: return null
        return try {
            client.getSessionTailState(sessionId, directory)
        } catch (e: Exception) {
            logger.warn("[OpenCode] Completion check failed to read messages: ${e.message}")
            null
        }
    }

    private fun isCompletionSettled(
        sessionId: String,
        snapshot: TurnSnapshot?,
        tail: ai.opencode.ide.jetbrains.api.OpenCodeApiClient.SessionTailState?
    ): Boolean {
        // The IDE's own blue progress bar keeps animating while indexes rebuild after the files
        // the agent wrote; announcing then looks like "still running" to the user.
        if (com.intellij.openapi.project.DumbService.getInstance(project).isDumb) {
            logger.info("[OpenCode] Completion deferred: IDE is indexing")
            return false
        }
        if (tail == null) return snapshot != null && isSessionTreeIdle(sessionId)
        // A tail already resolved by an earlier turn (or suppressed as aborted/sub-agent) is stale:
        // the server message list lags behind SSE, so never announce it a second time.
        if (isTailResolved(sessionId, tail.messageId)) {
            logger.info("[OpenCode] Completion deferred: tail ${tail.messageId} was already resolved (session $sessionId)")
            lastSettledMessageIds.remove(sessionId)
            return false
        }
        // When SSE already reported this turn's message, wait for the server tail to catch up.
        // If the expected id was itself resolved already it belongs to an earlier turn (missed
        // busy/clearTurnState or late SSE event), so the new tail is still a valid completion.
        val expectedMessageId = currentTurnMessageKeys[sessionId]
        if (expectedMessageId != null && expectedMessageId != tail.messageId &&
            !isTailResolved(sessionId, expectedMessageId)) {
            logger.info("[OpenCode] Completion deferred: tail ${tail.messageId} is not this turn's message $expectedMessageId (session $sessionId)")
            lastSettledMessageIds.remove(sessionId)
            return false
        }
        if (!tail.completed || tail.runningTools > 0 || tail.finishReason == "tool-calls") {
            lastSettledMessageIds.remove(sessionId)
            logger.info("[OpenCode] Still running: ${tail.messageId} completed=${tail.completed} runningTools=${tail.runningTools} finishReason=${tail.finishReason} (session $sessionId)")
            return false
        }
        val previous = lastSettledMessageIds.put(sessionId, tail.messageId)
        if (previous != tail.messageId) {
            logger.info("[OpenCode] Waiting for ${tail.messageId} to stay quiet (session $sessionId)")
            return false
        }
        return isSessionTreeIdle(sessionId)
    }

    private fun isSessionTreeIdle(sessionId: String): Boolean {
        val client = apiClient ?: return true
        val directory = project.basePath ?: return true
        val statuses = try {
            client.getSessionStatuses(directory)
        } catch (e: Exception) {
            logger.warn("[OpenCode] Completion check could not read session status: ${e.message}")
            return true
        }
        val busyIds = statuses.filter { it.status.isBusy() || it.status.isRetry() }.map { it.sessionID }.toSet()
        if (busyIds.isEmpty()) return true
        val sessions = try {
            client.getSessions(directory)
        } catch (e: Exception) {
            logger.warn("[OpenCode] Completion check could not list sessions: ${e.message}")
            return false
        }
        val childrenByParent = sessions.groupBy { it.parentID }
        val subtree = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(sessionId)
        while (queue.isNotEmpty() && subtree.size < 500) {
            val current = queue.removeFirst()
            if (!subtree.add(current)) continue
            childrenByParent[current].orEmpty().forEach { queue.add(it.id) }
        }
        return busyIds.none { it in subtree }
    }

    private fun cancelCompletionAnnouncement(sessionId: String) {
        pendingCompletionTasks.remove(sessionId)?.cancel(false)
        completionEpoch.merge(sessionId, 1L, Long::plus)
    }

    private fun announceCompletion(sessionId: String, snapshot: TurnSnapshot?, completedAt: Long?) {
        val now = System.currentTimeMillis()
        val turnText = snapshot?.let { "Turn #${it.turnNumber} finished" } ?: "Session is now idle"
        val finishedAt = normalizeCompletionTime(completedAt, now)
        val delayText = finishedAt?.let { " after ${now - it}ms" } ?: ""
        logger.info("[OpenCode] Completion announced for $sessionId: $turnText (finishedAt=${finishedAt ?: "unknown"}$delayText)")
        onCompletionAnnounced?.invoke(sessionId, snapshot, finishedAt)
        sendNotification(
            "OpenCode Task Completed",
            "$turnText. Checking for changes...",
            replacePrevious = true,
            timestampMs = finishedAt ?: now,
            groupId = completionNotificationGroup()
        )
        try {
            java.awt.Toolkit.getDefaultToolkit().beep()
        } catch (e: Throwable) {
            logger.debug("[OpenCode] Completion sound failed: ${e.message}")
        }
        speakCompletion(COMPLETION_SPEECH_TEXT)
    }

    private fun speakCompletion(text: String) {
        val override = completionSpeakerOverride
        if (override != null) {
            override.speak(text)
            return
        }
        CompletionSpeechService.getInstance().speak(text)
    }

    /**
     * IntelliJ's macOS read-aloud announcer blocks behind a hung `say` process, so completion
     * balloons use a group without read-aloud and the plugin speaks through CompletionSpeaker.
     * Other platforms keep the existing group where the IDE announcer still works.
     */
    private fun completionNotificationGroup(): String =
        if (CompletionSpeaker.isPlatformSupported()) COMPLETION_NOTIFICATION_GROUP else "OpenCode"

    /**
     * The server records completion as epoch milliseconds, but tolerate second-based values
     * from older/custom servers. Reject timestamps that cannot belong to this completion.
     */
    private fun normalizeCompletionTime(completedAt: Long?, now: Long): Long? {
        if (completedAt == null || completedAt <= 0L) return null
        val epochMs = if (completedAt < 100_000_000_000L) completedAt * 1000L else completedAt
        return epochMs.takeIf { it in (now - 6 * 60 * 60 * 1000L)..(now + 60_000L) }
    }

    private fun sendNotification(
        title: String,
        content: String,
        type: NotificationType = NotificationType.INFORMATION,
        replacePrevious: Boolean = false,
        timestampMs: Long = System.currentTimeMillis(),
        groupId: String = "OpenCode"
    ) {
        val time = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .format(java.time.Instant.ofEpochMilli(timestampMs).atZone(java.time.ZoneId.systemDefault()))
        val message = "[$time] $content"
        invokeLater {
            if (project.isDisposed) return@invokeLater
            if (replacePrevious) lastIdleNotification?.expire()
            val notification = NotificationGroupManager.getInstance()
                .getNotificationGroup(groupId)
                .createNotification(title, message, type)
                .setImportant(true)
            if (replacePrevious) lastIdleNotification = notification
            notification.notify(project)
            try {
                SystemNotifications.getInstance().notify("OpenCode", title, message)
            } catch (e: Throwable) {
                logger.debug("[OpenCode] System notification failed: ${e.message}")
            }
        }
    }

    override fun dispose() {
        KetraTermBridge.detach(this)
        val basePath = project.basePath
        val released = OpenCodeTerminalFileEditorProvider.forgetProject(project)
        // Only dispose a project-local test speaker; the shared application speech service stays
        // alive for other open projects and is disposed with the application.
        completionSpeakerOverride?.dispose()
        completionSpeakerOverride = null
        disconnectAndReset(killProcess = false)
        logger.info("[OpenCode] Project closed ($basePath): released $released terminal registration(s), no process killed")
    }

    private fun disconnectAndReset(killProcess: Boolean = true) {
        KetraTermBridge.close(this)
        connectionManagerTask?.cancel(true); sseListener?.disconnect(); isConnected.set(false); isConnecting.set(false)
        turnMessageIds.clear(); turnPendingPayloads.clear(); turnSnapshots.clear(); turnIdleWaiting.clear(); turnBarrierTasks.values.forEach { it.cancel(false) }; turnBarrierTasks.clear()
        pendingCompletionTasks.values.forEach { it.cancel(false) }; pendingCompletionTasks.clear()
        announcedCompletionKeys.clear(); completionEpoch.clear(); currentTurnMessageKeys.clear(); lastAnnouncementAt.clear(); lastSettledMessageIds.clear(); lastActivityAt.clear(); resolvedCompletionTailIds.clear(); completionTurnSeqs.clear()
        if (killProcess) {
            terminateProcess()
            terminalVirtualFile?.let { OpenCodeTerminalFileEditorProvider.disposeWidget(it, null) }
        } else {
            terminalVirtualFile?.let { OpenCodeTerminalFileEditorProvider.unregisterWidget(it) }
        }
        terminalVirtualFile = null; terminalEditor = null; webVirtualFile = null; port = null; hostname = "127.0.0.1"; apiClient = null
        lastServerProtocol = null
        warnedUnsupportedPaste.clear()
        v2SessionOwnership.clear()
        v2ChildSessions.clear()
    }

    private fun terminateProcess() {
        KetraTermBridge.close(this)
        try {
            val process = terminalEditor?.terminalWidget?.processTtyConnector?.process
            if (process?.isAlive == true) {
                // A V2 local launch wraps serve + TUI in the terminal shell; stop descendants
                // (server and TUI) before the terminal shell so explicit disconnect does not
                // leave an orphaned serve process behind.
                try { process.descendants().forEach { it.destroy() } } catch (_: Exception) {}
                process.destroy()
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        } catch (_: Exception) {}
    }

    private fun showReconnectOrNewDialog(running: Boolean) {
        val msg = if (running) "Session active. Restore UI?" else "Server dead. Restart?"
        ApplicationManager.getApplication().invokeLater {
            val res = Messages.showYesNoCancelDialog(project, msg, "OpenCode", if (running) "Restore" else "Restart", "New", "Cancel", Messages.getQuestionIcon())
            if (res == Messages.YES) if (running) restoreUiForMode() else restartServer(lastMode)
            else if (res == Messages.NO) { disconnectAndReset(); showConnectionDialog() }
        }
    }

    private fun showConnectionDialog() {
        AppExecutorUtil.getAppExecutorService().submit {
            val suggested = PortFinder.findAvailablePort()
            ApplicationManager.getApplication().invokeLater {
                OpenCodeConnectDialog.show(project, suggested)?.let { 
                    processConnectionChoice(it.hostname, it.port, it.password, it.useWebInterface, it.customBasePath) 
                }
            }
        }
    }

    private fun processConnectionChoice(h: String, p: Int, pwd: String?, web: Boolean, customBasePath: String? = null) {
        val safeH = h.trim().ifBlank { "127.0.0.1" }
        val local = safeH in listOf("0.0.0.0", "127.0.0.1", "localhost")
        
        AppExecutorUtil.getAppExecutorService().submit {
            val a = if (!pwd.isNullOrBlank()) ProcessAuthDetector.ServerAuth("opencode", pwd) else if (local) ProcessAuthDetector.detectAuthForPort(p) else ProcessAuthDetector.ServerAuth("opencode", null)
            val running = if (local) PortFinder.isOpenCodeRunningOnPort(p, safeH, a.username, a.password) else true
            val occupied = if (local && !running) !PortFinder.isPortAvailable(p) else false
            // Protocol and CLI version detection can perform network/process I/O, so do it on
            // this background thread before scheduling UI work on the EDT.
            val cliProtocol = if (local) detectOpenCodeBinary()?.let { detectCliProtocol(it) } else null
            val apiHost = if (safeH == "0.0.0.0") "127.0.0.1" else safeH
            val serverProtocol = if (running) {
                OpenCodeApiClient(apiHost, p, a.username, a.password).detectProtocolBlocking()
            } else null

            ApplicationManager.getApplication().invokeLater {
                if (running) {
                    lastMode = if (!local) ConnectionMode.REMOTE else if (web) ConnectionMode.WEB else ConnectionMode.TERMINAL
                    // For remote (!local), strict headless unless web mode.
                    // For local, if running, we also just connect (headless or web), we do NOT spawn a new terminal.
                    connectToExistingServer(safeH, p, a, web, web, customBasePath, serverProtocol)
                } else if (occupied) {
                    val choice = Messages.showYesNoDialog(
                        project,
                        "Port $p is in use but did not pass the health check.\nIt might be an older OpenCode version or a different service.\n\nTry to connect anyway?",
                        "Connection Warning",
                        "Connect Anyway",
                        "Cancel",
                        Messages.getWarningIcon()
                    )
                    if (choice == Messages.YES) {
                        lastMode = if (!local) ConnectionMode.REMOTE else if (web) ConnectionMode.WEB else ConnectionMode.TERMINAL
                        connectToExistingServer(safeH, p, a, web, web, customBasePath, serverProtocol)
                    } else {
                        showConnectionDialog()
                    }
                } else {
                    // Not running and not occupied -> Start new server
                    if (!local) {
                         // Safety net: If remote host is not running, we cannot "start" it locally.
                         Messages.showErrorDialog(project, "Cannot connect to remote server $safeH:$p (Not reachable).", "Connection Failed")
                         showConnectionDialog()
                    } else {
                        lastMode = if (web) ConnectionMode.WEB else ConnectionMode.TERMINAL
                        val protocol = cliProtocol ?: ApiProtocol.V1
                        lastServerProtocol = protocol
                        if (web) createWebTerminal(safeH, p, a.password, customBasePath, protocol)
                        else createLocalTerminal(safeH, p, a.password, customBasePath, protocol)
                    }
                }
            }
        }
    }

    private fun connectToExistingServer(
        h: String,
        p: Int,
        a: ProcessAuthDetector.ServerAuth,
        ui: Boolean,
        web: Boolean,
        customBasePath: String? = null,
        serverProtocol: ApiProtocol? = null
    ) {
        hostname = h; port = p; username = a.username; password = a.password
        if (serverProtocol != null) lastServerProtocol = serverProtocol
        val protocol = serverProtocol ?: cachedCliProtocol ?: ApiProtocol.V1
        if (ui) {
            if (web) createWebUI(h, p, protocol)
            else createTerminalUIInternal(
                h, p, a.password, false, null, customBasePath, protocol,
                if (protocol == ApiProtocol.V2) TerminalLaunch.V2_ATTACH_TUI else TerminalLaunch.LEGACY
            )
        } else {
            ApplicationManager.getApplication().invokeLater { Messages.showInfoMessage(project, "Connected to $h:$p", "OpenCode") }
        }
        initializeApiClient(h, p); startConnectionManager()
    }

    private fun createWebUI(h: String, p: Int, protocol: ApiProtocol? = null, webPassword: String? = password) {
        val resolvedProtocol = protocol ?: apiClient?.cachedProtocolOrNull() ?: lastServerProtocol ?: cachedCliProtocol ?: ApiProtocol.V1
        webVirtualFile = WebModeSupport.openWebTab(project, h, p, webPassword, { if (webVirtualFile == null) terminateProcess() }, resolvedProtocol)
    }

    private fun generateLocalPassword(): String =
        java.util.UUID.randomUUID().toString().replace("-", "") + java.util.UUID.randomUUID().toString().replace("-", "")

    private fun createWebTerminal(
        h: String,
        p: Int,
        pwd: String?,
        customBasePath: String? = null,
        protocol: ApiProtocol? = null
    ) {
        AppExecutorUtil.getAppExecutorService().submit {
            val bin = detectOpenCodeBinary()
            if (bin == null) {
                showCliNotFoundError()
                return@submit
            }
            val resolvedProtocol = protocol ?: detectCliProtocol(bin)
            // V2 standalone serve always requires a password (it generates an unknown one
            // when OPENCODE_PASSWORD is unset), so create a local secret when the user left
            // the optional dialog field empty. V1 keeps its no-auth behavior.
            val effectivePwd = if (resolvedProtocol == ApiProtocol.V2 && pwd.isNullOrBlank()) generateLocalPassword() else pwd
            lastServerProtocol = resolvedProtocol
            username = "opencode"
            password = effectivePwd
            ApplicationManager.getApplication().invokeLater {
                hostname = h; port = p; lastMode = ConnectionMode.WEB
                createTerminalUIInternal(
                    h, p, effectivePwd, true, bin, customBasePath, resolvedProtocol,
                    if (resolvedProtocol == ApiProtocol.V2) TerminalLaunch.V2_SERVE_ONLY else TerminalLaunch.LEGACY
                )
            }
            // Increase timeout to 30s for all platforms
            val probeHost = if (h.isBlank() || h.trim() == "0.0.0.0") "127.0.0.1" else h.trim()
            if (!PortFinder.waitForPort(p, probeHost, timeoutMs = 30000, requireHealth = true)) {
                logger.warn("[OpenCode] Initial waitForPort (Web) timed out for $h:$p, starting ConnectionManager anyway")
            }

            // Even if it timed out, we might still want the UI and the API client to try reconnecting
            ApplicationManager.getApplication().invokeLater { createWebUI(h, p, resolvedProtocol, effectivePwd) }
            initializeApiClient(h, p)
            startConnectionManager()
        }
    }

    private fun createLocalTerminal(
        h: String,
        p: Int,
        pwd: String?,
        customBasePath: String? = null,
        protocol: ApiProtocol? = null
    ) {
        val safeH = h.trim().ifBlank { "127.0.0.1" }
        if (safeH !in listOf("0.0.0.0", "127.0.0.1", "localhost")) {
            // Guard: Never attempt to spawn local terminal for remote host
            connectToExistingServer(safeH, p, ProcessAuthDetector.ServerAuth("opencode", pwd), false, false, customBasePath)
            return
        }
        AppExecutorUtil.getAppExecutorService().submit {
            val bin = detectOpenCodeBinary()
            if (bin == null) {
                showCliNotFoundError()
                return@submit
            }
            val resolvedProtocol = protocol ?: detectCliProtocol(bin)
            val effectivePwd = if (resolvedProtocol == ApiProtocol.V2 && pwd.isNullOrBlank()) generateLocalPassword() else pwd
            lastServerProtocol = resolvedProtocol
            username = "opencode"
            password = effectivePwd
            ApplicationManager.getApplication().invokeLater {
                hostname = h; port = p; lastMode = ConnectionMode.TERMINAL
                createTerminalUIInternal(
                    h, p, effectivePwd, true, bin, customBasePath, resolvedProtocol,
                    if (resolvedProtocol == ApiProtocol.V2) TerminalLaunch.V2_START_TUI else TerminalLaunch.LEGACY
                )
            }
            // Increase timeout to 30s for all platforms (Windows startup can be slow)
            val probeHost = if (h.isBlank() || h.trim() == "0.0.0.0") "127.0.0.1" else h.trim()
            if (!PortFinder.waitForPort(p, probeHost, timeoutMs = 30000)) {
                logger.warn("[OpenCode] Initial waitForPort timed out for $h:$p, starting ConnectionManager anyway")
            }

            initializeApiClient(h, p)
            startConnectionManager()
        }
    }

    private fun createTerminalUIInternal(
        h: String,
        p: Int,
        pwd: String?,
        cont: Boolean = true,
        command: String? = null,
        customBasePath: String? = null,
        protocol: ApiProtocol = ApiProtocol.V1,
        launch: TerminalLaunch = TerminalLaunch.LEGACY
    ) {
        // Match the previous bytecode-injected KetraTerm path: use the KetraTerm tab when
        // available, otherwise fall through to the built-in terminal widget.
        if (lastMode == ConnectionMode.TERMINAL && KetraTermBridge.shouldUseKetraTerm(project)) {
            val kbin = command ?: getOpenCodeBinary()
            val kcmd = buildOpenCodeCommand(kbin, h, p, pwd, cont, launch)
            if (KetraTermBridge.open(this, project, p, kcmd, customBasePath)) return
        }
        val t = "$OPEN_CODE_TAB_PREFIX($p)"
        val wd = customBasePath ?: project.basePath
        val w = TerminalView.getInstance(project).createLocalShellWidget(wd, t)
        OpenCodeTerminalLinkFilter.install(project, w)
        val f = OpenCodeTerminalVirtualFile(t)
        terminalVirtualFile = f; OpenCodeTerminalFileEditorProvider.registerWidget(f, w, project)
        val effectiveLaunch = if (protocol == ApiProtocol.V1) TerminalLaunch.LEGACY else launch
        ApplicationManager.getApplication().invokeLater {
            terminalEditor = FileEditorManager.getInstance(project).openFile(f, true).firstOrNull { it is OpenCodeTerminalFileEditor } as? OpenCodeTerminalFileEditor
            terminalEditor?.let { 
                val cmd = command ?: getOpenCodeBinary()
                w.executeCommand(buildOpenCodeCommand(cmd, h, p, pwd, cont, effectiveLaunch)); pinTerminalTab(f)
            }
            OpenCodeWindowLayout.maximizeEditor(project)
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    internal fun buildV2LocalStartScript(command: String, h: String, p: Int, pwd: String?, cont: Boolean): String {
        val host = h.trim().ifBlank { "127.0.0.1" }
        val clientHost = if (host == "0.0.0.0") "127.0.0.1" else host
        val url = "http://$clientHost:$p"
        val envPrefix = if (pwd.isNullOrBlank()) "" else "OPENCODE_PASSWORD=${shellQuote(pwd)} "
        val bin = shellQuote(command)
        val logFile = java.io.File(System.getProperty("java.io.tmpdir"), "opencode-ide-server-$p.log").absolutePath
        val d = "$"
        return envPrefix + bin + " serve --hostname " + shellQuote(host) + " --port $p >" + shellQuote(logFile) + " 2>&1 & " +
            "__oc_pid=" + d + "!; " +
            "__oc_i=0; while [ " + d + "__oc_i -lt 150 ] && kill -0 " + d + "__oc_pid 2>/dev/null; do " +
            "curl -s -o /dev/null " + shellQuote("$url/api/info") + " && break; " +
            "__oc_i=" + d + "((__oc_i + 1)); sleep 0.2; done; " +
            envPrefix + bin + " --server " + shellQuote(url) + (if (cont) " --continue" else "") + "; " +
            "kill " + d + "__oc_pid 2>/dev/null; unset __oc_pid __oc_i"
    }

    private fun buildV2LocalStartScriptWindows(command: String, h: String, p: Int, pwd: String?, cont: Boolean): String {
        val host = h.trim().ifBlank { "127.0.0.1" }
        val clientHost = if (host == "0.0.0.0") "127.0.0.1" else host
        val url = "http://$clientHost:$p"
        fun psQuote(value: String): String = "'" + value.replace("'", "''") + "'"
        val script = buildString {
            if (!pwd.isNullOrBlank()) append("\$env:OPENCODE_PASSWORD=").append(psQuote(pwd)).append("; ")
            append("\$oc = Start-Process -FilePath ").append(psQuote(command))
                .append(" -ArgumentList 'serve','--hostname',").append(psQuote(host))
                .append(",'--port','").append(p).append("' -PassThru -WindowStyle Hidden; ")
            append("try { \$i=0; while (\$i -lt 150 -and -not \$oc.HasExited) { ")
                .append("try { \$c = New-Object Net.Sockets.TcpClient; \$c.Connect('").append(clientHost).append("',")
                .append(p).append("); \$c.Close(); break } catch {}; ")
                .append("Start-Sleep -Milliseconds 200; \$i++ }; ")
            append("& ").append(psQuote(command)).append(" --server ").append(psQuote(url))
                .append(if (cont) " --continue" else "")
                .append(" } finally { if (\$oc -and -not \$oc.HasExited) { Stop-Process -Id \$oc.Id -Force } }")
        }
        return "powershell -NoLogo -NoProfile -Command \"" + script.replace("\"", "\\\"") + "\""
    }

    private fun buildOpenCodeCommand(
        command: String,
        h: String,
        p: Int,
        pwd: String?,
        cont: Boolean,
        launch: TerminalLaunch = TerminalLaunch.LEGACY
    ): String {
        // V1 / legacy behavior is intentionally unchanged.
        if (launch == TerminalLaunch.LEGACY) {
            // Quote command if it contains spaces (e.g. absolute path on Windows)
            val cmdSafe = if (command.contains(" ")) "\"$command\"" else command
            val base = "$cmdSafe --hostname $h --port $p${if (cont) " --continue" else ""}"
            if (pwd.isNullOrBlank()) return base
            return if (isWindows()) "cmd /c \"set \"OPENCODE_SERVER_PASSWORD=${pwd.replace("\"", "\\\"")}\" && $base\"" else "OPENCODE_SERVER_PASSWORD='${pwd.replace("'", "'\\''")}' $base"
        }
        val host = h.trim().ifBlank { "127.0.0.1" }
        val clientHost = if (host == "0.0.0.0") "127.0.0.1" else host
        val url = "http://$clientHost:$p"
        val envPrefix = if (pwd.isNullOrBlank()) "" else "OPENCODE_PASSWORD=${shellQuote(pwd)} "
        val bin = shellQuote(command)
        return when (launch) {
            TerminalLaunch.V2_START_TUI ->
                if (isWindows()) buildV2LocalStartScriptWindows(command, h, p, pwd, cont)
                else buildV2LocalStartScript(command, h, p, pwd, cont)
            TerminalLaunch.V2_ATTACH_TUI ->
                envPrefix + bin + " --server " + shellQuote(url) + (if (cont) " --continue" else "")
            TerminalLaunch.V2_SERVE_ONLY ->
                envPrefix + bin + " serve --hostname " + shellQuote(host) + " --port $p"
            TerminalLaunch.LEGACY -> error("handled above")
        }
    }

    @Volatile private var _cachedBinary: String? = null

    private fun getOpenCodeBinary(): String {
        _cachedBinary?.let { return it }

        // Fast check common paths (safe for EDT - no process execution)
        val home = System.getProperty("user.home")
        val candidates = if (isWindows()) {
            listOf(
                java.io.File(home, ".opencode/bin/opencode.exe"),
                java.io.File("C:\\Program Files\\opencode\\opencode.exe"),
                java.io.File(System.getenv("LOCALAPPDATA") ?: "", "opencode\\opencode.exe"),
            )
        } else {
            listOf(
                java.io.File(home, ".opencode/bin/opencode"),
                java.io.File("/opt/homebrew/bin/opencode"),
                java.io.File("/usr/local/bin/opencode"),
                java.io.File("/home/linuxbrew/.linuxbrew/bin/opencode"),
                java.io.File(home, ".linuxbrew/bin/opencode"),
                java.io.File("/usr/bin/opencode"),
                java.io.File("/snap/bin/opencode"),
            )
        }
        
        for (candidate in candidates) {
            if (candidate.exists() && candidate.canExecute()) {
                val path = candidate.absolutePath
                logger.info("[OpenCode] Resolved CLI to: $path")
                _cachedBinary = path
                return path
            }
        }

        return "opencode"
    }

    /** Detect OpenCode binary path (Background thread safe) */
    private fun detectOpenCodeBinary(): String? {
        val home = System.getProperty("user.home")
        val exe = if (isWindows()) ".exe" else ""
        
        // Check common installation paths (ordered by priority)
        val candidates = if (isWindows()) {
            listOf(
                java.io.File(home, ".opencode/bin/opencode.exe"),
                java.io.File("C:\\Program Files\\opencode\\opencode.exe"),
                java.io.File("C:\\Program Files (x86)\\opencode\\opencode.exe"),
                java.io.File(System.getenv("LOCALAPPDATA") ?: "", "opencode\\opencode.exe"),
            )
        } else {
            listOf(
                java.io.File(home, ".opencode/bin/opencode"),           // npm global install
                java.io.File("/opt/homebrew/bin/opencode"),             // macOS ARM Homebrew
                java.io.File("/usr/local/bin/opencode"),                // macOS Intel Homebrew / Linux standard
                java.io.File("/home/linuxbrew/.linuxbrew/bin/opencode"),// Linux Homebrew
                java.io.File(home, ".linuxbrew/bin/opencode"),          // Linux Homebrew (user install)
                java.io.File("/usr/bin/opencode"),                      // System package manager
                java.io.File("/snap/bin/opencode"),                     // Snap install
            )
        }
        
        for (candidate in candidates) {
            if (candidate.exists() && candidate.canExecute()) {
                logger.info("[OpenCode] Detected CLI at: ${candidate.absolutePath}")
                _cachedBinary = candidate.absolutePath
                return candidate.absolutePath
            }
        }

        // Fallback: Check PATH (may fail in sandboxed environments like Snap)
        if (checkOpenCodeCliAvailable()) {
            logger.info("[OpenCode] CLI detected in PATH")
            _cachedBinary = "opencode"
            return "opencode"
        }

        return null
    }

    /** Detect whether the installed CLI is V1 or V2 (background thread only; cached). */
    private fun detectCliProtocol(bin: String): ApiProtocol {
        cachedCliProtocol?.let { return it }
        val output = try {
            CapturingProcessHandler(GeneralCommandLine(bin, "--version")).runProcess(5000).stdout.trim()
        } catch (e: Exception) {
            logger.debug("[OpenCode] CLI version detection failed: ${e.message}")
            ""
        }
        val protocol = ApiProtocol.fromCliVersion(output)
        logger.info("[OpenCode] CLI version output='$output' -> ${protocol.displayName}")
        cachedCliProtocol = protocol
        return protocol
    }

    /** Check CLI availability (safe for background thread) */
    private fun checkOpenCodeCliAvailable(): Boolean {
        val cmds = if (isWindows()) {
            listOf(
                listOf("cmd", "/c", "where", "opencode"),
                listOf("powershell", "-Command", "Get-Command opencode")
            )
        } else {
            listOf(
                listOf("which", "opencode"),
                listOf("sh", "-lc", "command -v opencode")
            )
        }
        return cmds.any { try { CapturingProcessHandler(GeneralCommandLine(it)).runProcess(5000).exitCode == 0 } catch (_: Exception) { false } }
    }
    
    /** Show CLI not found error (must call on any thread, will dispatch to EDT) */
    private fun showCliNotFoundError() {
        ApplicationManager.getApplication().invokeLater {
            Messages.showErrorDialog(project, "OpenCode CLI not found.", "Error")
        }
    }

    private fun isWindows() = System.getProperty("os.name", "").lowercase().contains("windows")
    private fun pinTerminalTab(f: VirtualFile) { try { FileEditorManagerEx.getInstanceEx(project).currentWindow?.setFilePinned(f, true) } catch (_: Exception) {} }
    private fun restartServer(m: ConnectionMode) {
        val h = hostname; val p = port ?: return; val pwd = password
        val proto = lastServerProtocol ?: apiClient?.cachedProtocolOrNull() ?: cachedCliProtocol ?: ApiProtocol.V1
        disconnectAndReset(); hostname = h; port = p; password = pwd; lastMode = m; lastServerProtocol = proto
        if (m == ConnectionMode.WEB) createWebTerminal(h, p, pwd, null, proto)
        else if (m == ConnectionMode.REMOTE) connectToExistingServer(h, p, ProcessAuthDetector.ServerAuth("opencode", pwd), false, false, null, proto)
        else createLocalTerminal(h, p, pwd, null, proto)
    }
    private fun focusTerminalUI() {
        if (KetraTermBridge.focus(this)) return
        val file = terminalVirtualFile ?: webVirtualFile ?: return
        FileEditorManager.getInstance(project).openFile(file, true)
        OpenCodeWindowLayout.maximizeEditor(project)
    }
    private fun restoreUiForMode() { 
        when (lastMode) { 
            ConnectionMode.TERMINAL -> ensureTerminalUi()
            ConnectionMode.WEB -> ensureWebUi()
            ConnectionMode.REMOTE -> restoreRemoteConnection()
            else -> showConnectionDialog() 
        } 
    }
    private fun ensureTerminalUi() { 
        if (KetraTermBridge.focus(this)) return
        val f = terminalVirtualFile
        if (f != null && OpenCodeTerminalFileEditorProvider.hasWidget(f)) {
            focusTerminalUI()
        } else {
            // Terminal UI doesn't exist: attach a new TUI to the still-running server.
            try {
                val proto = apiClient?.cachedProtocolOrNull() ?: lastServerProtocol ?: cachedCliProtocol ?: ApiProtocol.V1
                createTerminalUIInternal(
                    hostname, port ?: return, password, false, null, null, proto,
                    if (proto == ApiProtocol.V2) TerminalLaunch.V2_ATTACH_TUI else TerminalLaunch.LEGACY
                )
            } catch (e: Exception) {
                logger.warn("[OpenCode] Failed to create terminal UI", e)
                ApplicationManager.getApplication().invokeLater {
                    Messages.showErrorDialog(project, "Failed to create terminal: ${e.message}", "OpenCode")
                }
            }
        }
    }
    private fun ensureWebUi() {
        if (webVirtualFile != null) focusTerminalUI()
        else createWebUI(hostname, port ?: return, lastServerProtocol ?: apiClient?.cachedProtocolOrNull())
    }
    private fun restoreRemoteConnection() {
        // For remote connections, verify connection is alive and show status
        val p = port ?: return
        val h = hostname
        AppExecutorUtil.getAppExecutorService().submit {
            val running = PortFinder.isOpenCodeRunningOnPort(p, h, username, password)
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (running) {
                    if (!isConnected.get()) {
                        // Reconnect SSE if not connected
                        initializeApiClient(h, p)
                        startConnectionManager()
                    }
                    Messages.showInfoMessage(project, "Connected to $h:$p", "OpenCode")
                } else {
                    Messages.showWarningDialog(project, "Remote server $h:$p is not reachable.", "OpenCode")
                }
            }
        }
    }
    private fun showHeadlessStatusDialog() { ApplicationManager.getApplication().invokeLater { if (Messages.showYesNoDialog(project, "Connected to $hostname:$port (Headless). Disconnect?", "OpenCode", "Disconnect", "Keep", Messages.getInformationIcon()) == Messages.YES) disconnectAndReset() } }
    
    private fun schedulePasteAttempt(t: String, l: Int, d: Long) { 
        if (l <= 0 || project.isDisposed) {
            if (l <= 0 && !project.isDisposed) {
                logger.warn("[Paste] All retries exhausted for: $t")
            }
            return
        }
        AppExecutorUtil.getAppScheduledExecutorService().schedule({ 
            ApplicationManager.getApplication().invokeLater { 
                if (!project.isDisposed) {
                    if (!pasteToTerminal(t)) {
                        schedulePasteAttempt(t, l - 1, d)
                    }
                }
            } 
        }, d, TimeUnit.MILLISECONDS) 
    }

    private fun extractPartMessageInfo(p: JsonElement): PartMessageInfo? { if (!p.isJsonObject) return null; val o = p.asJsonObject; val mId = o.get("messageID")?.asString; val sId = o.get("sessionID")?.asString; return if (mId != null && sId != null) PartMessageInfo(sId, mId) else null }
    private data class PartMessageInfo(val sessionId: String, val messageId: String)
}
