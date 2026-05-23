package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import java.io.File

private const val TAG = "CloudflaredInstaller"

class CloudflaredInstaller(private val context: Context) {

    data class Result(val executable: File)

    fun resolveExecutable(): kotlin.Result<Result> {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val binary = File(nativeDir, "libcloudflared.so")
        Log.i(TAG, "Resolving cloudflared binary at: ${binary.absolutePath}")

        if (!binary.exists()) {
            Log.e(TAG, "cloudflared binary not found at ${binary.absolutePath}")
            return kotlin.Result.failure(
                IllegalStateException("cloudflared binary not found in nativeLibraryDir: $nativeDir")
            )
        }

        if (!binary.canExecute()) {
            Log.i(TAG, "Setting execute permission on cloudflared binary")
            if (!binary.setExecutable(true)) {
                Log.w(TAG, "Failed to set execute permission, trying anyway")
            }
        }

        Log.i(TAG, "cloudflared binary resolved successfully: ${binary.absolutePath} (${binary.length()} bytes)")
        return kotlin.Result.success(Result(executable = binary))
    }
}
