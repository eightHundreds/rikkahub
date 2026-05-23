package me.rerere.rikkahub.web

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File

private const val TAG = "CloudflaredInstaller"
private const val NATIVE_LIB_NAME = "libcloudflared.so"

/**
 * Resolves the bundled cloudflared ELF shipped as a JNI library
 * (`app/src/main/jniLibs/<abi>/libcloudflared.so`).
 *
 * Android blocks executing binaries extracted into filesDir/code_cache on many devices
 * (errno 13). Native libraries under [Context.applicationInfo.nativeLibraryDir] are
 * installed executable by the system.
 *
 * Build: [scripts/build-cloudflared-android.sh]
 */
class CloudflaredInstaller(private val context: Context) {

    fun resolveExecutable(): Result<File> {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val libFile = File(nativeDir, NATIVE_LIB_NAME)
        if (libFile.exists() && libFile.length() > 0L) {
            Log.i(TAG, "Using cloudflared at ${libFile.absolutePath}")
            return Result.success(libFile)
        }

        val abis = Build.SUPPORTED_ABIS.joinToString()
        return Result.failure(
            UnsupportedOperationException(
                "cloudflared ($NATIVE_LIB_NAME) not found in nativeLibraryDir ($nativeDir). " +
                    "Device ABIs: $abis. Run scripts/build-cloudflared-android.sh, then rebuild the app.",
            ),
        )
    }
}
