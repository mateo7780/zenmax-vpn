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
 * Flow:
 *  1. On first call, extracts the binary from APK assets → app's files dir
 *  2. Writes config JSON to a temp file
 *  3. Executes: ./sing-box run -c <config>
 *  4. Monitors stdout/stderr in background
 *  5. Kills process on stop()
 *
 * The TUN file descriptor is passed via the config JSON's `"fd"` field.
 * sing-box inherits the fd from the parent process (ZenVpnService).
 */
class SingBoxRunner(private val context: Context) {

    companion object {
        private const val TAG = "SingBoxRunner"
        private const val BINARY_NAME = "sing-box"
        private const val CONFIG_FILE = "sing-box-config.json"
        private const val ASSET_BINARY = "sing-box-arm64"
    }

    private var process: Process? = null
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    /**
     * Ensure the sing-box binary is available in the app's files directory.
     * Returns the absolute path to the binary, or null if extraction failed.
     */
    fun ensureBinary(): String? {
        // Use getDir("bin") — files/ has noexec mount flag on Android 7+
        val binDir = context.getDir("bin", Context.MODE_PRIVATE)
        binDir.mkdirs()
        val binaryFile = File(binDir, BINARY_NAME)

        // Already extracted?
        if (binaryFile.exists() && binaryFile.canExecute()) {
            LogCollector.i(TAG, "Binary already exists: ${binaryFile.absolutePath}")
            return binaryFile.absolutePath
        }

        // Try to extract from assets
        return try {
            LogCollector.i(TAG, "Extracting sing-box binary from assets...")
            context.assets.open(ASSET_BINARY).use { input ->
                binaryFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            // Make executable — critical!
            binaryFile.setExecutable(true, false)
            binaryFile.setReadable(true, false)

            LogCollector.i(TAG, "Binary extracted: ${binaryFile.absolutePath} (${binaryFile.length()} bytes)")
            binaryFile.absolutePath
        } catch (e: Exception) {
            LogCollector.e(TAG, "Failed to extract binary from assets: ${e.message}", e)
            val fallback = findBinaryInPath()
            fallback
        }
    }

    private fun findBinaryInPath(): String? {
        val locations = listOf(
            "/data/local/tmp/sing-box",
            "/system/bin/sing-box",
            context.getDir("bin", Context.MODE_PRIVATE).absolutePath + "/$BINARY_NAME"
        )
        for (loc in locations) {
            val f = File(loc)
            if (f.exists() && f.canExecute()) {
                LogCollector.i(TAG, "Found binary at: $loc")
                return loc
            }
        }
        return null
    }

    /**
     * Start sing-box with the given config JSON.
     * The TUN fd must already be set in the config's inbound section.
     */
    fun start(configJson: String) {
        if (running.get()) {
            LogCollector.w(TAG, "Already running — ignoring start()")
            return
        }

        val binaryPath = ensureBinary()
        if (binaryPath == null) {
            LogCollector.e(TAG, "No sing-box binary available — cannot start")
            throw RuntimeException("sing-box binary not found")
        }

        // Write config to file (same executable directory)
        val binDir = context.getDir("bin", Context.MODE_PRIVATE)
        val configFile = File(binDir, CONFIG_FILE)
        configFile.writeText(configJson)
        LogCollector.i(TAG, "Config written: ${configFile.absolutePath} (${configJson.length} chars)")

        // Start process
        try {
            val pb = ProcessBuilder(
                binaryPath,
                "run",
                "--disable-color",
                "-c", configFile.absolutePath
            )
            pb.redirectErrorStream(true)
            pb.directory(binDir)
            pb.environment()["HOME"] = context.filesDir.absolutePath

            process = pb.start()
            running.set(true)

            // Monitor output in background thread
            readerThread = Thread({
                try {
                    val reader = BufferedReader(InputStreamReader(process!!.inputStream))
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val msg = line ?: continue
                        LogCollector.i(TAG, "[sing-box] $msg")
                        // Filter noisy lines
                        if (msg.contains("INF") || msg.contains("WRN") || msg.contains("ERR")) {
                            Log.d(TAG, "[sing-box] $msg")
                        }
                    }
                } catch (e: Exception) {
                    if (running.get()) {
                        LogCollector.e(TAG, "Error reading sing-box output: ${e.message}")
                    }
                }
                // Process exited
                if (running.getAndSet(false)) {
                    val exitCode = try { process?.exitValue() } catch (_: Exception) { -1 }
                    LogCollector.w(TAG, "sing-box process exited with code: $exitCode")
                }
            }, "sing-box-reader").apply {
                isDaemon = true
                start()
            }

            // Give it a moment to start
            Thread.sleep(200)
            if (!running.get()) {
                throw RuntimeException("sing-box failed to start")
            }

            LogCollector.i(TAG, "sing-box process started (pid=${process?.toString()})")
        } catch (e: Exception) {
            running.set(false)
            process?.destroyForcibly()
            process = null
            LogCollector.e(TAG, "Failed to start sing-box: ${e.message}", e)
            throw e
        }
    }

    /**
     * Stop the sing-box process.
     */
    fun stop() {
        if (!running.getAndSet(false)) {
            LogCollector.i(TAG, "Not running — nothing to stop")
            return
        }
        LogCollector.i(TAG, "Stopping sing-box process...")
        try {
            process?.destroy()
            // Wait up to 3 seconds for graceful shutdown
            val p = process
            if (p != null) {
                Thread {
                    try {
                        p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                        if (p.isAlive) {
                            p.destroyForcibly()
                            LogCollector.i(TAG, "sing-box force-killed")
                        }
                    } catch (_: Exception) {}
                }.start()
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "Error stopping sing-box: ${e.message}")
        }
        process = null
        readerThread = null
    }

    fun isRunning(): Boolean = running.get()
}
