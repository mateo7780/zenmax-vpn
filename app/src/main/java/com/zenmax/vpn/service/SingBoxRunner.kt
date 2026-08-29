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
 * With android:extractNativeLibs="true", Android extracts it to nativeLibraryDir.
 * We execute DIRECTLY from nativeLibraryDir — the only SELinux-approved exec path.
 */
class SingBoxRunner(private val context: Context) {

    companion object {
        private const val TAG = "SingBoxRunner"
        private const val SO_NAME = "libsingbox.so"
        private const val CONFIG_FILE = "sing-box-config.json"
    }

    private var process: Process? = null
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    fun ensureBinary(): String? {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val nativeSo = File(nativeDir, SO_NAME)

        LogCollector.i(TAG, "=== Binary search ===")
        LogCollector.i(TAG, "nativeLibDir: ${nativeDir.absolutePath}")

        if (nativeSo.exists() && nativeSo.length() > 1000) {
            LogCollector.i(TAG, "Found: ${nativeSo.absolutePath} size=${nativeSo.length()}")
            // Execute directly from nativeLibraryDir — only executable path on Android
            return nativeSo.absolutePath
        }

        // Diagnostic
        try {
            val files = nativeDir.listFiles() ?: emptyArray()
            LogCollector.e(TAG, "nativeLibDir files: ${files.joinToString { "${it.name}(${it.length()})" }}")
        } catch (_: Exception) {}

        LogCollector.e(TAG, "=== NO BINARY FOUND ===")
        return null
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

        // Write config next to the binary (in nativeLibraryDir — writable)
        val nativeDir = File(binaryPath).parentFile!!
        val configFile = File(nativeDir, CONFIG_FILE)
        configFile.writeText(configJson)

        try {
            LogCollector.i(TAG, "Executing: $binaryPath run -c ${configFile.absolutePath}")
            val pb = ProcessBuilder(binaryPath, "run", "--disable-color", "-c", configFile.absolutePath)
            pb.redirectErrorStream(true)
            pb.directory(nativeDir)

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

            Thread.sleep(500)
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
