package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "CloudflareTunnelManager"
private const val TRY_CLOUDFLARE_TIMEOUT_MS = 30_000L

data class CloudflareTunnelState(
    val isRunning: Boolean = false,
    val isLoading: Boolean = false,
    val publicUrl: String? = null,
    val error: String? = null,
    val mode: String = "unknown"
)

class CloudflareTunnelManager(
    private val context: Context,
    private val installer: CloudflaredInstaller
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null
    private var logReaderJob: Job? = null
    private var timeoutJob: Job? = null

    private val _state = MutableStateFlow(CloudflareTunnelState())
    val state: StateFlow<CloudflareTunnelState> = _state.asStateFlow()

    fun start(port: Int, token: String = "", hostname: String = "") {
        if (process != null) {
            Log.w(TAG, "Tunnel already running, ignoring start request")
            return
        }

        val mode = if (token.isBlank()) "TryCloudflare (quick)" else "Named tunnel"
        Log.i(TAG, "start() called: mode=$mode, port=$port")
        _state.value = CloudflareTunnelState(isLoading = true, mode = mode)

        val resolveResult = installer.resolveExecutable()
        if (resolveResult.isFailure) {
            val error = "Binary resolution failed: ${resolveResult.exceptionOrNull()?.message}"
            Log.e(TAG, error)
            _state.value = CloudflareTunnelState(error = error, mode = mode)
            return
        }

        val executable = resolveResult.getOrNull()!!.executable
        Log.i(TAG, "Binary resolved: ${executable.absolutePath}")

        scope.launch {
            try {
                val args = buildCommandLineArgs(executable, port, token, hostname)
                Log.i(TAG, "Starting cloudflared: ${args.joinToString(" ")}")

                val pb = ProcessBuilder(args)
                pb.redirectErrorStream(true)
                val p = pb.start()
                process = p
                Log.i(TAG, "cloudflared process started (pid=${p.pid()})")
                _state.value = _state.value.copy(isLoading = false, isRunning = true)

                startLogReader(p, mode)

                // Wait for process to exit
                val exitCode = withContext(Dispatchers.IO) { p.waitFor() }
                Log.i(TAG, "cloudflared process exited with code $exitCode")
                if (exitCode != 0 && _state.value.publicUrl == null) {
                    _state.value = _state.value.copy(
                        error = "cloudflared exited with code $exitCode",
                        isRunning = false
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to start cloudflared", e)
                _state.value = _state.value.copy(
                    error = "Failed to start: ${e.message}",
                    isRunning = false,
                    isLoading = false
                )
            } finally {
                process = null
                timeoutJob?.cancel()
                logReaderJob?.cancel()
            }
        }
    }

    private fun buildCommandLineArgs(
        executable: java.io.File,
        port: Int,
        token: String,
        hostname: String
    ): List<String> {
        return if (token.isBlank()) {
            // TryCloudflare quick tunnel mode
            listOf(executable.absolutePath, "tunnel", "--url", "http://localhost:$port", "--no-autoupdate")
        } else {
            // Named tunnel mode
            val args = mutableListOf(
                executable.absolutePath, "tunnel", "--url", "http://localhost:$port", "--no-autoupdate"
            )
            if (token.isNotBlank()) args.addAll(listOf("--token", token))
            if (hostname.isNotBlank()) args.addAll(listOf("--hostname", hostname))
            args
        }
    }

    private fun startLogReader(process: Process, mode: String) {
        logReaderJob = scope.launch {
            try {
                val reader = process.inputStream.bufferedReader()
                var line: String?
                while (isActive) {
                    line = withContext(Dispatchers.IO) { reader.readLine() } ?: break
                    Log.d(TAG, "cloudflared: $line")

                    if (line.contains("trycloudflare.com")) {
                        val url = extractUrl(line)
                        if (url != null) {
                            Log.i(TAG, "TryCloudflare URL parsed: $url")
                            _state.value = _state.value.copy(publicUrl = url, isRunning = true, isLoading = false)
                            timeoutJob?.cancel()
                        }
                    }

                    if (line.contains("error", ignoreCase = true) || line.contains("failed", ignoreCase = true)) {
                        Log.w(TAG, "cloudflared error: $line")
                    }
                    if (line.contains("Incorrect Usage", ignoreCase = true)) {
                        Log.w(TAG, "cloudflared incorrect usage: $line")
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Log reader exception", e)
            }
        }

        // Timeout for TryCloudflare mode
        if (mode.contains("TryCloudflare", ignoreCase = true)) {
            timeoutJob = scope.launch {
                delay(TRY_CLOUDFLARE_TIMEOUT_MS)
                if (_state.value.publicUrl == null && _state.value.isRunning) {
                    val error = "TryCloudflare URL not received within 30s. Check network connectivity or try again."
                    Log.w(TAG, error)
                    _state.value = _state.value.copy(error = error)
                }
            }
        }
    }

    private fun extractUrl(line: String): String? {
        val regex = Regex("https://[a-zA-Z0-9-]+\\.trycloudflare\\.com")
        return regex.find(line)?.value
    }

    fun stop() {
        Log.i(TAG, "Stopping cloudflare tunnel")
        timeoutJob?.cancel()
        logReaderJob?.cancel()
        process?.destroyForcibly()
        process = null
        _state.value = CloudflareTunnelState()
        Log.i(TAG, "Cloudflare tunnel stopped")
    }
}
