package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.ConnectionHistoryCodec
import com.nextgenfix.netmergepro.model.ConnectionHistoryEntry
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Thread-safe bounded ring buffer storing recent finished/failed connections (newest first).
 */
class ConnectionHistoryTracker(
    private val maxEntries: Int = ConnectionHistoryCodec.MAX_HISTORY_ENTRIES
) {
    private val lock = Any()
    private val entries = ArrayDeque<ConnectionHistoryEntry>()
    private val listeners = CopyOnWriteArrayList<(List<ConnectionHistoryEntry>) -> Unit>()

    fun seed(initial: List<ConnectionHistoryEntry>) = synchronized(lock) {
        entries.clear()
        initial.take(maxEntries).forEach { entries.addLast(it) }
    }

    fun record(entry: ConnectionHistoryEntry) {
        val snapshot = synchronized(lock) {
            entries.addFirst(entry)
            while (entries.size > maxEntries) {
                entries.removeLast()
            }
            entries.toList()
        }
        listeners.forEach { it(snapshot) }
    }

    fun snapshot(): List<ConnectionHistoryEntry> = synchronized(lock) {
        entries.toList()
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
        listeners.forEach { it(emptyList()) }
    }

    fun addListener(listener: (List<ConnectionHistoryEntry>) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (List<ConnectionHistoryEntry>) -> Unit) {
        listeners.remove(listener)
    }
}
