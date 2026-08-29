package com.zenmax.vpn.log

import android.util.Log
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lightweight in-app log collector.
 * Keeps last [MAX_ENTRIES] entries in memory.
 * Each entry: timestamp, tag, level, message.
 */
object LogCollector {

    private const val MAX_ENTRIES = 500

    data class Entry(
        val time: String,
        val tag: String,
        val level: String, // I / W / E / D
        val message: String
    ) {
        fun format(): String = "$time [$level/$tag] $message"
    }

    private val entries = CopyOnWriteArrayList<Entry>()
    private val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun d(tag: String, msg: String) = add("D", tag, msg)
    @Synchronized
    fun i(tag: String, msg: String) = add("I", tag, msg)
    @Synchronized
    fun w(tag: String, msg: String) = add("W", tag, msg)
    @Synchronized
    fun e(tag: String, msg: String, t: Throwable? = null) {
        add("E", tag, msg)
        if (t != null) add("E", tag, t.stackTraceToString())
    }

    private fun add(level: String, tag: String, msg: String) {
        val entry = Entry(
            time = sdf.format(Date()),
            tag = tag,
            level = level,
            message = msg
        )
        entries.add(entry)
        // Trim if over limit
        while (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
        }
    }

    /** Get all entries formatted for display */
    fun getAllFormatted(): String {
        val sb = StringBuilder()
        for (e in entries) {
            sb.appendLine(e.format())
        }
        return sb.toString()
    }

    /** Get all entries as list */
    fun getAll(): List<Entry> = entries.toList()

    /** Clear all entries */
    fun clear() = entries.clear()

    /** Entry count */
    fun size(): Int = entries.size
}
