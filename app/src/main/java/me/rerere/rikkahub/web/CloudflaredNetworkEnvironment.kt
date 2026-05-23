package me.rerere.rikkahub.web

import android.os.Build
import android.util.Log
import java.io.File

private const val TAG = "CloudflaredNetwork"

/** Public DNS for cloudflared `--dns-resolver-addrs` (bypass broken Android [::1]:53). */
private val DNS_RESOLVER_ADDRS = listOf("1.1.1.1:53", "8.8.8.8:53")

/**
 * Only valid for `cloudflared tunnel run` (named tunnel). Quick mode (`tunnel --url`) rejects this flag.
 */
fun cloudflaredDnsResolverCliArgsForTunnelRun(): List<String> = buildList {
    DNS_RESOLVER_ADDRS.forEach { addr ->
        add("--dns-resolver-addrs")
        add(addr)
    }
}

/**
 * Go's net resolver in the cloudflared subprocess does not use the VPN app's DNS.
 * Inject explicit DNS flags + HTTP(S)_PROXY so TryCloudflare API calls can use the
 * same proxy as the system browser (standard Go [ProxyFromEnvironment]).
 */
fun applyCloudflaredProcessEnvironment(
    builder: ProcessBuilder,
    workDir: File,
    tmpDir: File,
    userHttpProxy: String,
) {
    builder.environment()["HOME"] = workDir.absolutePath
    builder.environment()["TMPDIR"] = tmpDir.absolutePath

    resolveHttpProxyUrl(userHttpProxy)?.let { proxy ->
        builder.environment()["HTTP_PROXY"] = proxy
        builder.environment()["HTTPS_PROXY"] = proxy
        builder.environment()["ALL_PROXY"] = proxy
        builder.environment()["NO_PROXY"] = "127.0.0.1,localhost"
        Log.i(TAG, "cloudflared HTTP proxy: $proxy")
    } ?: Log.i(TAG, "cloudflared HTTP proxy: (none)")
}

fun resolveHttpProxyUrl(userConfigured: String): String? {
    userConfigured.trim().takeIf { it.isNotEmpty() }?.let { return normalizeProxyUrl(it) }
    return detectSystemHttpProxy()
}

private fun detectSystemHttpProxy(): String? {
    val host = System.getProperty("https.proxyHost")
        ?: System.getProperty("http.proxyHost")
        ?: return null
    val port = System.getProperty("https.proxyPort")
        ?: System.getProperty("http.proxyPort")
        ?: return null
    return normalizeProxyUrl("http://$host:$port")
}

private fun normalizeProxyUrl(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.contains("://")) trimmed else "http://$trimmed"
}

/** Emulator alias to host loopback; useful when only Mac Clash is running. */
fun defaultEmulatorHostProxyHint(): String? {
    if (!isProbablyEmulator()) return null
    return "http://10.0.2.2:7890"
}

private fun isProbablyEmulator(): Boolean {
    return Build.FINGERPRINT.contains("generic", ignoreCase = true) ||
        Build.MODEL.contains("Emulator", ignoreCase = true) ||
        Build.MODEL.contains("Android SDK built for", ignoreCase = true)
}
