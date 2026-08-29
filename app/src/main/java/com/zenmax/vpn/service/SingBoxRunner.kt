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
 * Binary is bundled as libsingbox.so in jniLibs/arm64-v8a/.
 * Android installs it in nativeLibraryDir where SELinux allows execution.
 */
class SingBoxRunner(private val context: Context) {

    companion object {
        private const val TAG = "SingBoxRunner"
        private const val SO_NAME = "libsingbox.so"
        private const val BINARY_NAME = "sing-box"
        private const val CONFIG_FILE = "sing-box-config.json"
    }

    private var process: Process? = null
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    /**
     * Find and prepare the sing-box binary.
     * Diagnostic logging at every step.
     */
    fun ensureBinary(): String? {
        val binDir = context.getDir("bin", Context.MODE_PRIVATE)
        binDir.mkdirs()
        val localCopy = File(binDir, BINARY_NAME)

        // Log all paths for debugging
        LogCollector.i(TAG, "=== Binary search ===")
        LogCollector.i(TAG, "nativeLibDir: ${context.applicationInfo.nativeLibraryDir}")
        LogCollector.i(TAG, "filesDir: ${context.filesDir}")
        LogCollector.i(TAG, "binDir: ${binDir.absolutePath}")

        // List nativeLibraryDir contents
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        if (nativeDir.exists()) {
            val files = nativeDir.listFiles() ?: emptyArray()
            LogCollector.i(TAG, "nativeLibDir files (${files.size}): ${files.joinToString { "${it.name}(${it.length()})" }}")
        } else {
            LogCollector.e(TAG, "nativeLibDir DOES NOT EXIST")
        }

        // List binDir contents
        val binFiles = binDir.listFiles() ?: emptyArray()
        LogCollector.i(TAG, "binDir files (${binFiles.size}): ${binFiles.joinToString { "${it.name}(${it.length()})" }}")

        // 1. Check binDir for existing copy
        if (localCopy.exists()) {
            LogCollector.i(TAG, "Found in binDir: ${localCopy.absolutePath} size=${localCopy.length()} exec=${localCopy.canExecute()}")
            if (localCopy.canExecute()) return localCopy.absolutePath
            LogCollector.w(TAG, "Exists but NOT executable — will re-copy")
        }

        // 2. Check nativeLibraryDir for .so
        val nativeSo = File(nativeDir, SO_NAME)
        LogCollector.i(TAG, "Checking nativeLibDir for $SO_NAME: exists=${nativeSo.exists()}")
        if (nativeSo.exists()) {
            LogCollector.i(TAG, "Found native .so: ${nativeSo.absolutePath} size=${nativeSo.length()}")
            try {
                nativeSo.inputStream().use { inp ->
                    localCopy.outputStream().use { out -> inp.copyTo(out) }
                }
                localCopy.setExecutable(true, false)
                localCopy.setReadable(true, false)
                LogCollector.i(TAG, "Copied to binDir: ${localCopy.absolutePath} exec=${localCopy.canExecute()}")
                if (localCopy.canExecute()) return localCopy.absolutePath
            } catch (e: Exception) {
                LogCollector.e(TAG, "Copy failed: ${e.message}")
            }
            // Fallback: try direct from nativeDir
            nativeSo.setExecutable(true, false)
            LogCollector.i(TAG, "Fallback: exec from nativeDir directly")
            return nativeSo.absolutePath
        }

        // 3. Try assets (legacy)
        try {
            context.assets.open("sing-box-arm64").use { }
            LogCollector.i(TAG, "Assets has sing-box-arm64")
        } catch (_: Exception) {
            LogCollector.e(TAG, "Assets: sing-box-arm64 NOT FOUND")
        }

        // 4. List ALL files in assets
        try {
            val assetFiles = context.assets.list("") ?: emptyArray()
            LogCollector.i(TAG, "assets/ files: ${assetFiles.joinToString()}")
        } catch (_: Exception) {}

        LogCollector.e(TAG, "=== NO BINARY FOUND ANYWHERE ===")
        return null
    }

    fun start(configJson: String) {
        if (running.get()) {
            LogCollector.w(TAG, "Already running")
            return
        }

        val binaryPath = ensureBinary()
        if (binaryPath == null) {
            LogCollector.e(TAG, "sing-box binary NOT FOUND — cannot start VPN")
            throw RuntimeException("sing-box binary not found")
        }

        val binDir = File(binaryPath).parentFile ?: context.getDir("bin", Context.MODE_PRIVATE)
        val configFile = File(binDir, CONFIG_FILE)
        configFile.writeText(configJson)

        try {
            LogCollector.i(TAG, "Executing: $binaryPath run -c ${configFile.absolutePath}")
            val pb = ProcessBuilder(binaryPath, "run", "--disable-color", "-c", configFile.absolutePath)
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
            LogCollector.i(TAG, "sing-box STARTED ✓")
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
        LogCollector.i(TAG, "Stopping...")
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
