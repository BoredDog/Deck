package com.nav.deck.tuner

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** In-memory ring buffer shown on the Debug screen; also mirrored to logcat under tag "Tuner". */
object DebugLog {
    enum class Level { INFO, WARN, ERROR }

    data class Entry(val time: Long, val level: Level, val tag: String, val message: String)

    private const val MAX_ENTRIES = 400
    private const val LOGCAT_TAG = "DeckEQ"

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries

    fun i(tag: String, message: String) = add(Level.INFO, tag, message, null)
    fun w(tag: String, message: String, t: Throwable? = null) = add(Level.WARN, tag, message, t)
    fun e(tag: String, message: String, t: Throwable? = null) = add(Level.ERROR, tag, message, t)

    fun clear() = _entries.update { emptyList() }

    private fun add(level: Level, tag: String, message: String, t: Throwable?) {
        val full = if (t != null) "$message — ${t.javaClass.simpleName}: ${t.message}" else message
        when (level) {
            Level.INFO -> Log.i(LOGCAT_TAG, "[$tag] $full")
            Level.WARN -> Log.w(LOGCAT_TAG, "[$tag] $full", t)
            Level.ERROR -> Log.e(LOGCAT_TAG, "[$tag] $full", t)
        }
        val entry = Entry(System.currentTimeMillis(), level, tag, full)
        _entries.update { (it + entry).takeLast(MAX_ENTRIES) }
    }
}
