package com.qiaoyujoe.vpnhelper

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object AppState {
    lateinit var settings: SettingsStore
        private set

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Runnable>()
    private val entryIdGen = AtomicLong(1)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Volatile var appVisible: Boolean = false
    @Volatile var vpnRunning: Boolean = false
    @Volatile var vpnStartMs: Long = 0L
    @Volatile var statusText: String = "待机"
    @Volatile var txBytes: Long = 0L
    @Volatile var rxBytes: Long = 0L
    @Volatile var probingProfileId: String? = null
    val probeErrors = java.util.concurrent.ConcurrentHashMap<String, String>()

    val activeConnections = AtomicInteger(0)
    val blockedQuicCount = AtomicInteger(0)
    val failCount = AtomicInteger(0)

    private val ringBuffer = ArrayDeque<DiagEntry>(150)
    private var lastDiagKey = ""
    private var lastDiagMs = 0L

    fun init(store: SettingsStore) {
        settings = store
    }

    fun listen(listener: Runnable) {
        listeners.add(listener)
    }

    fun unlisten(listener: Runnable) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listeners.forEach { it.run() }
        } else {
            main.post { listeners.forEach { it.run() } }
        }
    }

    fun recordDiag(host: String, detail: String, tag: String, state: DiagState) {
        val now = System.currentTimeMillis()
        val key = "$host|$detail"
        synchronized(ringBuffer) {
            if (key == lastDiagKey && now - lastDiagMs < 5000L) return
            lastDiagKey = key
            lastDiagMs = now
            val entry = DiagEntry(
                id = entryIdGen.getAndIncrement(),
                time = timeFmt.format(Date(now)),
                host = host,
                detail = detail,
                tag = tag,
                state = state
            )
            if (ringBuffer.size >= 150) ringBuffer.removeLast()
            ringBuffer.addFirst(entry)
        }
        if (state == DiagState.FAIL) failCount.incrementAndGet()
        notifyChanged()
    }

    fun snapshotDiags(): List<DiagEntry> = synchronized(ringBuffer) { ringBuffer.toList() }

    fun clearDiags() {
        synchronized(ringBuffer) { ringBuffer.clear() }
        failCount.set(0)
        blockedQuicCount.set(0)
        notifyChanged()
    }

    fun matchesBypass(host: String, ip: String?): Boolean {
        val rules = settings.bypassRules
        if (rules.isEmpty()) return false
        for (rule in rules) {
            if (matchWildcard(rule, host) || (ip != null && matchWildcard(rule, ip))) {
                return true
            }
        }
        return false
    }

    private fun matchWildcard(pattern: String, target: String): Boolean {
        val p = pattern.trim().lowercase()
        val t = target.trim().lowercase()
        if (p.isEmpty() || t.isEmpty()) return false
        if (p == t) return true
        if (p.startsWith("*.")) {
            val suffix = p.substring(1) // ".example.com"
            return t.endsWith(suffix) || t == p.substring(2)
        }
        if (p.endsWith(".*")) {
            return t.startsWith(p.dropLast(1))
        }
        return false
    }
}
