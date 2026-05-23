package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.startWebServer
import java.net.ServerSocket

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
    val tunnelPublicUrl: String? = null,
    val tunnelError: String? = null,
    val tunnelEnabled: Boolean = false
)

class WebServerManager(
    private val context: Context,
    private val appScope: AppScope,
    private val chatService: ChatService,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
    private val cloudflareTunnelManager: CloudflareTunnelManager
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private val nsdRegistrar = NsdServiceRegistrar(context)

    private val _state = MutableStateFlow(WebServerState())
    val state: StateFlow<WebServerState> = _state.asStateFlow()

    fun start(
        port: Int = 8080,
        serviceName: String = DEFAULT_SERVICE_NAME,
        localhostOnly: Boolean = false
    ) {
        if (server != null) {
            Log.w(TAG, "Server already running")
            return
        }

        appScope.launch {
            val settings = settingsStore.settingsFlowRaw.first()
            val publicTunnelEnabled = settings.cloudflarePublicTunnelEnabled
            val tunnelToken = settings.cloudflareTunnelToken
            val tunnelHostname = settings.cloudflareTunnelHostname
            Log.i(TAG, "start() called: port=$port, localhostOnly=$localhostOnly, publicTunnelEnabled=$publicTunnelEnabled, tunnelStartedForSession=${cloudflareTunnelManager.state.value.isRunning}")

            // When public tunnel is enabled, force localhost binding
            val effectiveLocalhostOnly = localhostOnly || publicTunnelEnabled
            val host = if (effectiveLocalhostOnly) HOST_LOOPBACK else HOST_ALL_INTERFACES
            val baseState = WebServerState(
                port = port,
                serviceName = serviceName,
                localhostOnly = effectiveLocalhostOnly,
                tunnelEnabled = publicTunnelEnabled
            )
            try {
                _state.value = _state.value.copy(isLoading = true)
                Log.i(TAG, "Starting web server on $host:$port (effectiveLocalhostOnly=$effectiveLocalhostOnly)")
                if (!isPortAvailable(port)) {
                    Log.w(TAG, "Port $port is already in use")
                    _state.value = baseState.copy(error = "Port $port is already in use")
                    return@launch
                }
                server = startWebServer(port = port, host = host) {
                    configureWebApi(context, chatService, conversationRepo, settingsStore, filesManager)
                }.start(wait = false)

                _state.value = baseState.copy(isRunning = true)
                // Register mDNS only for non-localhost LAN mode
                if (!effectiveLocalhostOnly) {
                    runCatching {
                        nsdRegistrar.register(
                            port = port,
                            serviceName = serviceName,
                            onRegistered = { info ->
                                _state.value = _state.value.copy(
                                    serviceName = info.serviceName,
                                    hostname = info.hostname,
                                    address = info.address.hostAddress
                                )
                            }
                        )
                    }.onFailure {
                        Log.w(TAG, "NSD register failed", it)
                    }
                }
                Log.i(TAG, "Web server started successfully on $host:$port")

                // Start Cloudflare tunnel if enabled
                if (publicTunnelEnabled) {
                    Log.i(TAG, "Public tunnel enabled, starting CloudflareTunnelManager (mode=${if (tunnelToken.isBlank()) "TryCloudflare" else "Named"}, port=$port)")
                    cloudflareTunnelManager.start(port = port, token = tunnelToken, hostname = tunnelHostname)
                    // Observe tunnel state and propagate to web server state
                    appScope.launch {
                        cloudflareTunnelManager.state.collect { tunnelState ->
                            Log.d(TAG, "Tunnel state updated: isRunning=${tunnelState.isRunning}, publicUrl=${tunnelState.publicUrl}, error=${tunnelState.error}")
                            _state.value = _state.value.copy(
                                tunnelPublicUrl = tunnelState.publicUrl,
                                tunnelError = tunnelState.error
                            )
                        }
                    }
                } else {
                    Log.i(TAG, "Public tunnel not enabled (publicTunnelEnabled=false)")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start web server", e)
                _state.value = baseState.copy(error = e.message)
            }
        }
    }

    fun stop() {
        _state.value =
            _state.value.copy(isRunning = false, isLoading = true, hostname = null, address = null, error = null, tunnelPublicUrl = null, tunnelError = null)
        appScope.launch {
            try {
                Log.i(TAG, "Stopping web server")
                cloudflareTunnelManager.stop()
                server?.stop(1000, 2000)
                server = null
                runCatching {
                    nsdRegistrar.unregister()
                }.onFailure {
                    Log.w(TAG, "NSD unregister failed", it)
                }
                _state.value = _state.value.copy(isLoading = false)
                Log.i(TAG, "Web server stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop web server", e)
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

    private fun isPortAvailable(port: Int): Boolean {
        return try {
            ServerSocket(port).use { true }
        } catch (e: Exception) {
            false
        }
    }
}
