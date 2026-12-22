package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.bot.CoreMemoryStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.startWebServer

private const val TAG = "WebServerManager"
private const val HOST_ALL_INTERFACES = "0.0.0.0"
private const val HOST_LOOPBACK = "127.0.0.1"

data class WebServerState(
    val isRunning: Boolean = false,
    val isLoading: Boolean = false,
    val port: Int = 8080,
    val serviceName: String = DEFAULT_SERVICE_NAME,
    val localhostOnly: Boolean = false,
    val hostname: String? = null,
    val address: String? = null,
    val error: String? = null,
    // Identifies which start() attempt produced this state. StateFlow only keeps the
    // latest value, so a collector sharing a dispatcher with the writer can miss an
    // intermediate emission entirely (see WebServerService.shouldStopOnError); comparing
    // this id against the one seen at subscribe time still detects a genuinely new
    // attempt even when that happens.
    val startId: Long = 0
)

class WebServerManager(
    private val context: Context,
    private val appScope: AppScope,
    private val chatService: ChatService,
    private val conversationRepo: ConversationRepository,
    private val folderRepo: FolderRepository,
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
    private val taskSessionRepository: TaskSessionRepository? = null,
    private val taskArtifactRepository: TaskArtifactRepository? = null,
    private val coreMemoryStore: CoreMemoryStore? = null,
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private val nsdRegistrar = NsdServiceRegistrar(context)

    private val _state = MutableStateFlow(WebServerState())
    val state: StateFlow<WebServerState> = _state.asStateFlow()

    private var nextStartId = 0L
    private val lifecycleLock = Any()
    private var lifecycleJob: Job? = null

    /**
     * Serialize start/stop/restart operations in FIFO order. Previously stop() launched an
     * async body that only cleared `server` later, so a following start()/restart() raced
     * and could see the stale server reference, return "already running", and leave the
     * service stopped for good.
     */
    private fun enqueueLifecycle(operation: suspend () -> Unit) {
        synchronized(lifecycleLock) {
            val previous = lifecycleJob
            lifecycleJob = appScope.launch {
                previous?.join()
                operation()
            }
        }
    }

    fun start(
        port: Int = 8080,
        serviceName: String = DEFAULT_SERVICE_NAME,
        localhostOnly: Boolean = false
    ) {
        // Assigned synchronously (before the async body below runs) so a caller that reads
        // state.value.startId right before calling start() gets a baseline that's guaranteed
        // to differ from every state this attempt writes, regardless of coroutine scheduling.
        val startId = ++nextStartId
        enqueueLifecycle {
            if (startId != nextStartId) return@enqueueLifecycle
            if (server != null) {
                Log.w(TAG, "Server already running")
                return@enqueueLifecycle
            }
            // 仅本机模式绑定回环地址
            val host = if (localhostOnly) HOST_LOOPBACK else HOST_ALL_INTERFACES
            val baseState = WebServerState(
                port = port,
                serviceName = serviceName,
                localhostOnly = localhostOnly,
                startId = startId
            )
            var startedServer: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
            try {
                _state.value = _state.value.copy(isLoading = true, error = null, startId = startId)
                val settings = settingsStore.settingsFlowRaw.first()
                // A stop or a newer start may have arrived while DataStore was loading.
                if (startId != nextStartId) return@enqueueLifecycle
                check(!settings.init) { "Web server settings are unavailable" }
                Log.i(TAG, "Starting web server on $host:$port")
                // Bind directly instead of pre-checking with ServerSocket (TOCTOU). A port
                // conflict surfaces as a start exception and is reported as an error state.
                val newServer = startWebServer(port = port, host = host) {
                    configureWebApi(
                        context = context,
                        chatService = chatService,
                        conversationRepo = conversationRepo,
                        folderRepo = folderRepo,
                        settingsStore = settingsStore,
                        filesManager = filesManager,
                        taskSessionRepository = taskSessionRepository,
                        taskArtifactRepository = taskArtifactRepository,
                        coreMemoryStore = coreMemoryStore,
                    )
                }
                startedServer = newServer
                newServer.startSuspend(wait = false)
                if (startId != nextStartId) {
                    try {
                        newServer.stopSuspend(1000, 2000)
                    } catch (_: Exception) {
                        // Best-effort cleanup of a superseded start attempt.
                    }
                    startedServer = null
                    return@enqueueLifecycle
                }
                server = newServer
                _state.value = baseState.copy(isRunning = true)
                // 仅局域网模式注册 mDNS
                if (!localhostOnly) {
                    runCatching {
                        nsdRegistrar.register(
                            port = port,
                            serviceName = serviceName,
                            onRegistered = { info ->
                                if (startId == nextStartId && server === newServer) {
                                    _state.value = _state.value.copy(
                                        serviceName = info.serviceName,
                                        hostname = info.hostname,
                                        address = info.address.hostAddress
                                    )
                                }
                            }
                        )
                    }.onFailure {
                        Log.w(TAG, "NSD register failed", it)
                    }
                }
                Log.i(TAG, "Web server started successfully on $host:$port")
            } catch (e: Exception) {
                startedServer?.let { failed ->
                    if (server !== failed) {
                        try {
                            failed.stopSuspend(1000, 2000)
                        } catch (_: Exception) {
                            // Best-effort cleanup of a failed start attempt.
                        }
                    }
                }
                if (startId != nextStartId) return@enqueueLifecycle
                Log.e(TAG, "Failed to start web server", e)
                server = null
                _state.value = baseState.copy(error = e.message ?: "Failed to start web server")
            }
        }
    }

    fun reportError(message: String) {
        _state.value = _state.value.copy(isRunning = false, isLoading = false, error = message)
    }

    fun stop() {
        ++nextStartId
        _state.value =
            _state.value.copy(isRunning = false, isLoading = true, hostname = null, address = null, error = null)
        enqueueLifecycle {
            try {
                Log.i(TAG, "Stopping web server")
                val current = server
                server = null
                current?.stopSuspend(1000, 2000)
                runCatching {
                    nsdRegistrar.unregister()
                }.onFailure {
                    Log.w(TAG, "NSD unregister failed", it)
                }
                _state.value = _state.value.copy(isLoading = false)
                Log.i(TAG, "Web server stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop web server", e)
                server = null
                _state.value = _state.value.copy(isLoading = false, error = e.message)
            }
        }
    }

    fun restart(
        port: Int = _state.value.port,
        serviceName: String = _state.value.serviceName,
        localhostOnly: Boolean = _state.value.localhostOnly
    ) {
        stop()
        start(port, serviceName, localhostOnly)
    }
}
