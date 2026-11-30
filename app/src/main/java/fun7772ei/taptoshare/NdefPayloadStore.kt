package fun7772ei.taptoshare

import android.nfc.NdefMessage
import android.nfc.NdefRecord
import java.util.concurrent.atomic.AtomicInteger

object NdefPayloadStore {
    const val MIME_TYPE = "application/vnd.taptoshare.v1"
    const val PACKAGE_NAME = "fun7772ei.taptoshare"
    private const val HCE_SESSION_STALE_NS = 1_500_000_000L

    private val lock = Any()

    @Volatile
    var activeNdefBytes: ByteArray? = null
        private set

    @Volatile
    var activeSummary: String = ""
        private set

    @Volatile
    private var hceSessionActive = false

    @Volatile
    private var lastHceApduNanos = 0L

    private var payloadOwnerToken: Any? = null

    val readCount = AtomicInteger(0)

    private var callbackOwnerToken: Any? = null
    private var onReadCompleted: ((Int) -> Unit)? = null
    private var onDeactivatedAfterRead: (() -> Unit)? = null

    fun registerCallbacks(
        ownerToken: Any,
        onRead: (Int) -> Unit,
        onDeactivated: () -> Unit
    ) {
        synchronized(lock) {
            callbackOwnerToken = ownerToken
            onReadCompleted = onRead
            onDeactivatedAfterRead = onDeactivated
        }
    }

    fun unregisterCallbacks(ownerToken: Any) {
        synchronized(lock) {
            if (callbackOwnerToken === ownerToken) {
                callbackOwnerToken = null
                onReadCompleted = null
                onDeactivatedAfterRead = null
            }
        }
    }

    fun measureNdefSize(json: String): Int {
        val mimeRecord = NdefRecord.createMime(MIME_TYPE, json.toByteArray(Charsets.UTF_8))
        val aarRecord = NdefRecord.createApplicationRecord(PACKAGE_NAME)
        val message = NdefMessage(arrayOf(mimeRecord, aarRecord))
        return message.toByteArray().size
    }

    fun setJsonPayload(json: String, summary: String, ownerToken: Any? = null) {
        val mimeRecord = NdefRecord.createMime(MIME_TYPE, json.toByteArray(Charsets.UTF_8))
        val aarRecord = NdefRecord.createApplicationRecord(PACKAGE_NAME)
        val message = NdefMessage(arrayOf(mimeRecord, aarRecord))
        synchronized(lock) {
            payloadOwnerToken = ownerToken
            activeNdefBytes = message.toByteArray()
            activeSummary = summary
        }
    }

    fun clear(ownerToken: Any? = null) {
        synchronized(lock) {
            if (ownerToken == null || payloadOwnerToken == null || payloadOwnerToken === ownerToken) {
                payloadOwnerToken = null
                activeNdefBytes = null
                activeSummary = ""
                hceSessionActive = false
            }
        }
    }

    fun markHceSessionActive(nowNanos: Long = System.nanoTime()) {
        hceSessionActive = true
        lastHceApduNanos = nowNanos
    }

    fun markHceSessionInactive(nowNanos: Long = System.nanoTime()) {
        hceSessionActive = false
        lastHceApduNanos = nowNanos
    }

    fun resetHceSessionState() {
        hceSessionActive = false
        lastHceApduNanos = 0L
    }

    fun isHceSessionBusy(recentWindowMs: Long = 600L, nowNanos: Long = System.nanoTime()): Boolean {
        val last = lastHceApduNanos
        if (last <= 0L) return false
        val elapsedNs = maxOf(0L, nowNanos - last)
        return (hceSessionActive && elapsedNs < HCE_SESSION_STALE_NS) ||
            (elapsedNs < recentWindowMs * 1_000_000L)
    }

    fun notifyReadCompleted(): Int {
        val count = readCount.incrementAndGet()
        val cb = synchronized(lock) { onReadCompleted }
        cb?.invoke(count)
        return count
    }

    fun notifyDeactivatedAfterRead() {
        val cb = synchronized(lock) { onDeactivatedAfterRead }
        cb?.invoke()
    }
}
