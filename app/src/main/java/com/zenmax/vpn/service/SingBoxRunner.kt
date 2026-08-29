package com.zenmax.vpn.service

import android.content.Context
import android.util.Log
import com.zenmax.vpn.log.LogCollector
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs sing-box as a subprocess.
 *
 * The binary is bundled as libsingbox.so in jniLibs/arm64-v8a/ so that
 * Android installs it in the native library directory (/data/app/.../lib/arm64/).
 * This is the ONLY path where SELinux allows execution on Android 10+.
 *
 * Flow:
 *  1. Find binary in nativeLibraryDir
 *  2. Copy to a writable temp location (native libs are read-only)
 *  3. Write config JSON to same location
 *  4. Execute: ./libsingbox.so run -c <config>
 *  5. Monitor stdout/stderr in background
 *  6. Kill process on stop()
 */
class SingBoxRunner(private val context: Context) {

    companion object {
        private const val TAG = "SingBoxRunner"
        private const val BINARY_NAME = "libsingbox.so"
        private const val CONFIG_FILE = "sing-box-config.json"
    }

    private var process: Process? = null
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    /**
     * Find the sing-box binary.
     * Returns the absolute path, or null if not found.
     */
    fun ensureBinary(): String? {
        // 1. Check if already copied to app_bin (writable copy)
        val binDir = context.getDir("bin", Context.MODE_PRIVATE)
        binDir.mkdirs()
        val localCopy = File(binDir, "sing-box")
        if (localCopy.exists() && localCopy.canExecute()) {
            LogCollector.i(TAG, "Binary exists: ${localCopy.absolutePath}")
            return localCopy.absolutePath
        }

        // 2. Try nativeLibraryDir — installed from jniLibs
        val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
        val nativeBinary = File(nativeLibDir, BINARY_NAME)
        if (nativeBinary.exists()) {
            LogCollector.i(TAG, "Found in nativeLibDir: ${nativeBinary.absolutePath} (${nativeBinary.length()} bytes)")
            // Copy to writable location (native lib dir is read-only)
            try {
                nativeBinary.inputStream().use { input ->
                    localCopy.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                localCopy.setExecutable(true, false)
                localCopy.setReadable(true, false)
                LogCollector.i(TAG, "Copied to: ${localCopy.absolutePath}")
                return localCopy.absolutePath
            } catch (e: Exception) {
                LogCollector.e(TAG, "Copy failed: ${e.message}")
            }
            // Fallback: try executing from nativeLibDir directly
            nativeBinary.setExecutable(true, false)
            return nativeBinary.absolutePath
        }

        // 3. Try legacy asset extraction (older installs)
        return try {
            LogCollector.i(TAG, "Extracting from assets (legacy)...")
            val assetBinary = File(localCopy.parentFile, "sing-box")
            context.assets.open("sing-box-arm64").use { input ->
                assetBinary.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            assetBinary.setExecutable(true, false)
            assetBinary.setReadable(true, false)
            LogCollector.i(TAG, "Extracted: ${assetBinary.absolutePath}")
            assetBinary.absolutePath
        } catch (e: Exception) {
            LogCollector.e(TAG, "No binary found: ${e.message}")
            null
        }
    }

    fun start(configJson: String) {
        if (running.get()) {
            LogCollector.w(TAG, "Already running")
            return
        }

        val binaryPath = ensureBinary()
        if (binaryPath == null) {
            LogCollector.e(TAG, "sing-box binary NOT FOUND")
            throw RuntimeException("sing-box binary not found")
        }

        val binDir = File(binaryPath).parentFile ?: context.getDir("bin", Context.MODE_PRIVATE)
        val configFile = File(binDir, CONFIG_FILE)
        configFile.writeText(configJson)
        LogCollector.i(TAG, "Config: ${configFile.absolutePath} (${configJson.length} chars)")

        try {
            val pb = ProcessBuilder(
                binaryPath,
                "run",
                "--disable-color",
                "-c", configFile.absolutePath
            )
            pb.redirectErrorStream(true)
            pb.directory(binDir)

            process = pb.start()
            running.set(true)

            readerThread = Thread({
                try {
                    val reader = BufferedReader(InputStreamReader(process!!.inputStream))
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val msg = line ?: continue
                        LogCollector.i(TAG, "[sing-box] $msg")
                        if (msg.contains("INF") || msg.contains("WRN") || msg.contains("ERR")) {
                            Log.d(TAG, "[sing-box] $msg")
                        }
                    }
                } catch (e: Exception) {
                    if (running.get()) LogCollector.e(TAG, "Read error: ${e.message}")
                }
                if (running.getAndSet(false)) {
                    val exitCode = try { process?.exitValue() } catch (_: Exception) { -1 }
                    LogCollector.w(TAG, "sing-box exited code=$exitCode")
                }
            }, "sing-box-reader").apply { isDaemon = true; start() }

            Thread.sleep(300)
            if (!running.get()) throw RuntimeException("sing-box failed to start")
            LogCollector.i(TAG, "sing-box STARTED from $binaryPath")
        } catch (e: Exception) {
            running.set(false)
            process?.destroyForcibly()
            process = null
            LogCollector.e(TAG, "START FAILED: ${e.message}", e)
            throw e
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        LogCollector.i(TAG, "Stopping sing-box...")
        try {
            process?.destroy()
            val p = process
            if (p != null) {
                Thread {
                    try {
                        p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                        if (p.isAlive) { p.destroyForcibly(); LogCollector.i(TAG, "Force-killed") }
                    } catch (_: Exception) {}
                }.start()
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "Stop error: ${e.message}")
        }
        process = null
    }

    fun isRunning(): Boolean = running.get()
}
