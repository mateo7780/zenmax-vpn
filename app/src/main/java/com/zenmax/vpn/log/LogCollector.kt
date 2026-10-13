package com.zenmax.vpn.log

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lightweight in-app log collector.
 * Keeps last [MAX_ENTRIES] in memory + persists to file so logs survive crashes.
 */
object LogCollector {

    private const val MAX_ENTRIES = 5000
    private const val LOG_FILE = "zenmax.log"

    data class Entry(
        val time: String,
        val tag: String,
        val level: String,
        val message: String
    ) {
        fun format(): String = "$time [$level/$tag] $message"
    }

    private val entries = CopyOnWriteArrayList<Entry>()
    private val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var filesDir: File? = null

    /**
     * File writes never run on caller threads (item 10): a single background
     * thread owns the file + rotation. Log.println stays synchronous (visible
     * in logcat instantly); the file follows milliseconds behind. Bounded
     * queue with drop-oldest — a log storm can never OOM or block the UI.
     */
    private val fileWriter: java.util.concurrent.ThreadPoolExecutor =
        java.util.concurrent.ThreadPoolExecutor(
            1, 1, 60L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue<Runnable>(2000),
            { r -> Thread(r, "zenmax-log").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy(),
        )

    private fun writeFileAsync(line: String) {
        try {
            fileWriter.execute { appendLine(line) }
        } catch (_: Exception) {}
    }

    private fun appendLine(line: String) {
        try {
            val f = filesDir?.let { File(it, LOG_FILE) } ?: return
            if (f.exists() && f.length() > 500 * 1024) {
                val lines = f.readLines().takeLast(2000)
                f.writeText(lines.joinToString("\n") + "\n")
            }
            f.appendText(line)
        } catch (_: Exception) {}
    }

    fun init(context: Context) {
        filesDir = context.filesDir
        // Previous crash log loads on the writer thread, never on the
        // caller's (init runs on the cold-start path — item 11).
        try {
            fileWriter.execute {
                try {
                    val f = File(filesDir, LOG_FILE)
                    if (f.exists() && f.length() > 0) {
                        val lines = f.readLines().takeLast(MAX_ENTRIES)
                        for (line in lines) {
                            // Re-parse as entry for display
                            entries.add(Entry(time = "", tag = "CRASH-LOG", level = "E", message = line))
                        }
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        // Global crash handler
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                e("CRASH", "Uncaught on ${thread.name}: ${throwable.message}", throwable)
                flushSync()
            } catch (_: Exception) {}
            prev?.uncaughtException(thread, throwable)
        }
    }

    @Synchronized
    fun d(tag: String, msg: String) = add("D", tag, msg)
    @Synchronized
    fun i(tag: String, msg: String) = add("I", tag, msg)
    @Synchronized
    fun w(tag: String, msg: String) = add("W", tag, msg)
    @Synchronized
    fun e(tag: String, msg: String, t: Throwable? = null) {
        add("E", tag, msg)
        if (t != null) add("E", tag, t.stackTraceToString().take(4000))
    }

    /** D-level noise that must never consume the buffer (chunk summaries and
     * errors stay; these repeat per connection/member and drown real signal).
     * DNS chatter stays filtered in release; debug builds keep it visible
     * (DNS_DEBUG) for tunnel diagnosis. */
    private val DNS_DEBUG = com.zenmax.vpn.BuildConfig.DEBUG

    private fun isLogSpam(level: String, msg: String): Boolean {
        if (level != "D") return false
        if (SPAM_SUBSTRINGS.any { msg.contains(it) }) return true
        // DNS chatter: filtered in release, visible in debug (DNS_DEBUG).
        return !DNS_DEBUG && DNS_SPAM_SUBSTRINGS.any { msg.contains(it) }
    }

    private val DNS_SPAM_SUBSTRINGS = listOf(
        "dns: exchanged",
        "dns: lookup domain",
        "dns: lookup succeed",
        "strategy rejected",
        "dns: match",
        // 5.3: FakeIP mapping lines visible in debug (proof the toggle
        // does something); release still filters them.
        "found fakeip domain",
    )

    /** FakeIP mappings seen (any build). Reset per connect, drained at stop. */
    @Volatile private var fakeipHits = 0
    fun resetFakeipHits() { fakeipHits = 0 }
    fun drainFakeipHits(): Int {
        val n = fakeipHits
        fakeipHits = 0
        return n
    }

    private val SPAM_SUBSTRINGS = listOf(
        "connection download closed",
        "connection upload finished",
        "close http-client",
        "XtlsPadding",
        "Xtls Unpadding",
        "XtlsFilterTls",
        "XtlsRead",
        "pre-match",
        "found user id",
        "found package name",
        "inbound connection from",
        "inbound connection to",
        "unavailable:",
    )

    private fun add(level: String, tag: String, msg: String) {
        val entry = Entry(time = sdf.format(Date()), tag = tag, level = level, message = msg)
        try { Log.println(if (level == "E") Log.ERROR else Log.INFO, tag, msg) } catch (_: Exception) {}
        // 5.3: count mappings even when the line itself is filtered.
        if (msg.contains("found fakeip domain")) {
            val n = ++fakeipHits
            if (DNS_DEBUG && n % 50 == 0) {
                val summary = Entry(time = entry.time, tag = "FakeDNS", level = "D", message = "mappings so far: $n")
                entries.add(summary)
                while (entries.size > MAX_ENTRIES) entries.removeAt(0)
                writeFileAsync(summary.format() + "\n")
            }
        }
        if (level == "D" && (msg.startsWith("findConnectionOwner:") || isLogSpam(level, msg))) return
        entries.add(entry)
        while (entries.size > MAX_ENTRIES) entries.removeAt(0)
        // File follows async on the single writer thread (never the caller).
        writeFileAsync(entry.format() + "\n")
    }

    private fun flushSync() {
        try {
            val f = filesDir?.let { File(it, LOG_FILE) } ?: return
            val sb = StringBuilder()
            for (e in entries) sb.appendLine(e.format())
            f.writeText(sb.toString())
        } catch (_: Exception) {}
    }

    fun getAllFormatted(): String {
        val sb = StringBuilder()
        for (e in entries) sb.appendLine(e.format())
        return sb.toString()
    }

    fun getAll(): List<Entry> = entries.toList()

    fun clear() {
        entries.clear()
        try {
            fileWriter.execute {
                try { filesDir?.let { File(it, LOG_FILE).delete() } } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    fun size(): Int = entries.size
}
