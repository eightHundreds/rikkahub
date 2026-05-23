package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "CloudflareTunnelManager"
private const val PROCESS_DESTROY_TIMEOUT_MS = 3_000L

/** How the tunnel is established. */
enum class CloudflareTunnelMode {
    /** `cloudflared tunnel run --token` — production; configure hostname in Cloudflare dashboard. */
    NAMED_TOKEN,
    /** `cloudflared tunnel --url` — TryCloudflare; dev only (no SSE). */
    QUICK,
}

data class CloudflareTunnelState(
    val isRunning: Boolean = false,
    val isLoading: Boolean = false,
    val mode: CloudflareTunnelMode? = null,
    val publicUrl: String? = null,
    val error: String? = null,
)

class CloudflareTunnelManager(
    private val context: Context,
    private val appScope: AppScope,
    private val installer: CloudflaredInstaller,
) {
    private var process: Process? = null
    private var logReaderJob: Job? = null

    private val _state = MutableStateFlow(CloudflareTunnelState())
    val state: StateFlow<CloudflareTunnelState> = _state.asStateFlow()

    fun start(
        localPort: Int,
        tunnelToken: String,
        customHostname: String,
        httpProxy: String = "",
    ) {
        if (process != null) {
            Log.w(TAG, "Tunnel already running")
            return
        }

        val mode = if (tunnelToken.isNotBlank()) {
            CloudflareTunnelMode.NAMED_TOKEN
        } else {
            CloudflareTunnelMode.QUICK
        }

        val initialPublicUrl = customHostname.trim().let { host ->
            if (mode == CloudflareTunnelMode.NAMED_TOKEN && host.isNotEmpty()) {
                if (host.startsWith("http://") || host.startsWith("https://")) host
                else "https://$host"
            } else {
                null
            }
        }

        _state.value = CloudflareTunnelState(
            isLoading = true,
            mode = mode,
            publicUrl = initialPublicUrl,
        )

        appScope.launch {
            val binary = installer.resolveExecutable().getOrElse { error ->
                _state.value = CloudflareTunnelState(error = error.message ?: error.toString())
                return@launch
            }

            val originUrl = "http://127.0.0.1:$localPort"
            val cliArgs = when (mode) {
                CloudflareTunnelMode.NAMED_TOKEN -> buildList {
                    add("tunnel")
                    add("run")
                    add("--token")
                    add(tunnelToken.trim())
                    addAll(cloudflaredDnsResolverCliArgsForTunnelRun())
                }
                CloudflareTunnelMode.QUICK -> listOf(
                    "tunnel",
                    "--url",
                    originUrl,
                )
            }

            try {
                val workDir = context.codeCacheDir
                val started = startCloudflaredProcess(binary, cliArgs, workDir, httpProxy)
                Log.i(TAG, "cloudflared process started")

                process = started
                _state.value = _state.value.copy(isRunning = true, isLoading = false)
                startLogReader(started, mode)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start cloudflared", e)
                process = null
                _state.value = CloudflareTunnelState(
                    mode = mode,
                    error = e.message ?: e.toString(),
                )
            }
        }
    }

    fun stop() {
        logReaderJob?.cancel()
        logReaderJob = null
        val proc = process
        process = null
        if (proc != null) {
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    proc.destroy()
                    if (!proc.waitFor(PROCESS_DESTROY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                    }
                }.onFailure {
                    Log.w(TAG, "Error stopping cloudflared", it)
                }
            }
        }
        _state.value = CloudflareTunnelState()
        Log.i(TAG, "Tunnel stopped")
    }

    private fun startLogReader(proc: Process, mode: CloudflareTunnelMode) {
        logReaderJob = appScope.launch(Dispatchers.IO) {
            proc.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (!isActive) return@useLines
                    Log.d(TAG, line)
                    if (mode == CloudflareTunnelMode.QUICK) {
                        parseQuickTunnelUrl(line)?.let { url ->
                            withContext(Dispatchers.Main) {
                                _state.value = _state.value.copy(publicUrl = url)
                            }
                        }
                    }
                    if (line.contains("Incorrect Usage", ignoreCase = true)) {
                        withContext(Dispatchers.Main) {
                            _state.value = _state.value.copy(error = line.trim())
                        }
                    } else if (line.contains("error", ignoreCase = true) ||
                        line.contains("failed", ignoreCase = true)
                    ) {
                        withContext(Dispatchers.Main) {
                            val current = _state.value
                            if (current.error == null) {
                                _state.value = current.copy(error = line)
                            }
                        }
                    }
                }
            }
            val exitCode = runCatching { proc.waitFor() }.getOrNull()
            Log.i(TAG, "cloudflared exited with code $exitCode")
            withContext(Dispatchers.Main) {
                if (process === proc) {
                    process = null
                    _state.value = _state.value.copy(
                        isRunning = false,
                        isLoading = false,
                        error = _state.value.error ?: "cloudflared exited (code=$exitCode)",
                    )
                }
            }
        }
    }

    private fun parseQuickTunnelUrl(line: String): String? {
        return QUICK_TUNNEL_URL_REGEX.find(line)?.value
    }

    private fun startCloudflaredProcess(
        binary: File,
        cliArgs: List<String>,
        workDir: File,
        httpProxy: String,
    ): Process {
        val directCommand = listOf(binary.absolutePath) + cliArgs
        return try {
            launchProcess(directCommand, workDir, httpProxy)
        } catch (e: IOException) {
            if (!isPermissionDenied(e)) throw e
            val linker = File("/system/bin/linker64")
            if (!linker.canExecute()) throw e
            Log.w(TAG, "Direct exec denied, retrying via linker64")
            val linkedCommand = listOf(linker.absolutePath, binary.absolutePath) + cliArgs
            launchProcess(linkedCommand, workDir, httpProxy)
        }
    }

    private fun launchProcess(command: List<String>, workDir: File, httpProxy: String): Process {
        Log.i(TAG, "Starting cloudflared: ${command.joinToString(" ")}")
        return ProcessBuilder(command)
            .redirectErrorStream(true)
            .directory(workDir)
            .apply {
                applyCloudflaredProcessEnvironment(
                    builder = this,
                    workDir = workDir,
                    tmpDir = context.cacheDir,
                    userHttpProxy = httpProxy,
                )
            }
            .start()
    }

    private fun isPermissionDenied(e: IOException): Boolean {
        val message = e.message.orEmpty()
        return message.contains("error=13", ignoreCase = true) ||
            message.contains("Permission denied", ignoreCase = true)
    }

    companion object {
        private val QUICK_TUNNEL_URL_REGEX =
            Regex("""https://[a-zA-Z0-9-]+\.trycloudflare\.com""", RegexOption.IGNORE_CASE)
    }
}
