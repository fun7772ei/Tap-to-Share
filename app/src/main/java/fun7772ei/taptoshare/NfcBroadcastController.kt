package fun7772ei.taptoshare

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.Locale

class NfcBroadcastController(
    private val activity: Activity,
    private val onLog: (String) -> Unit = {}
) {
    private enum class Mode {
        IDLE,
        PREPARING_MUTE,
        BROADCASTING,
        POST_READ_MUTED
    }

    companion object {
        private const val TAG = "TapShareNFC"
        private const val POST_READ_MUTE_FALLBACK_MS = 250L
        private const val OPLUS_REAPPLY_DELAY_MS = 350L
        private const val OPLUS_GUARD_INTERVAL_MS = 450L
        private const val OPLUS_STARTUP_SETTLE_MS = 450L
        private const val HCE_BUSY_GUARD_WINDOW_MS = 1_000L
        private const val UNEXPECTED_TAG_DEBOUNCE_MS = 200L
        private const val FOREGROUND_DISPATCH_REQ_CODE = 9011

        fun isOplusNfcDevice(): Boolean {
            val manufacturer = Build.MANUFACTURER.orEmpty().lowercase(Locale.US)
            val brand = Build.BRAND.orEmpty().lowercase(Locale.US)
            val oplusVendors = setOf("oppo", "oneplus", "realme")
            return manufacturer in oplusVendors || brand in oplusVendors
        }
    }

    private val nfcAdapter: NfcAdapter? = NfcAdapter.getDefaultAdapter(activity)
    private val cardEmulation: CardEmulation? = nfcAdapter?.let { CardEmulation.getInstance(it) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ownerToken = Any()

    private var pendingMuteRunnable: Runnable? = null
    private var guardRunnable: Runnable? = null
    private var oneShotReapplyRunnable: Runnable? = null
    private var discoveryOverridden = false
    private var foregroundDispatchActive = false
    private var isResumed = false
    private var lastResumeElapsedMs = 0L
    private var lastUnexpectedTagReapplyMs = 0L
    private var mode = Mode.IDLE

    val isBroadcasting: Boolean
        get() = mode == Mode.BROADCASTING

    var onReadFinished: ((Int) -> Unit)? = null
    var onMuted: (() -> Unit)? = null

    val isNfcSupported: Boolean
        get() = nfcAdapter != null && cardEmulation != null

    val isNfcEnabled: Boolean
        get() = nfcAdapter?.isEnabled == true

    fun attachListeners() {
        NdefPayloadStore.registerCallbacks(
            ownerToken = ownerToken,
            onRead = { count ->
                activity.runOnUiThread {
                    onLog("NFC読取完了 (count=$count)")
                    onReadFinished?.invoke(count)
                    if (isBroadcasting) {
                        schedulePostReadMute(POST_READ_MUTE_FALLBACK_MS)
                    }
                }
            },
            onDeactivated = {
                activity.runOnUiThread {
                    if (isBroadcasting) {
                        muteListenAfterRead()
                    }
                }
            }
        )
    }

    fun enterPreparingMute() {
        cancelScheduledRunnables()
        mode = Mode.PREPARING_MUTE
        NdefPayloadStore.clear(ownerToken)
        if (isResumed) {
            applyMute(scheduleOplusFollowup = true)
        }
    }

    fun startBroadcast(ndefJson: String, summary: String) {
        NdefPayloadStore.setJsonPayload(ndefJson, summary, ownerToken)
        mode = Mode.BROADCASTING
        if (isResumed) {
            activate()
        }
    }

    fun stopBroadcast() {
        cancelScheduledRunnables()
        mode = Mode.IDLE
        NdefPayloadStore.clear(ownerToken)
        deactivate()
    }

    fun onResume() {
        isResumed = true
        lastResumeElapsedMs = SystemClock.elapsedRealtime()
        attachListeners()
        when (mode) {
            Mode.BROADCASTING -> activate()
            Mode.PREPARING_MUTE, Mode.POST_READ_MUTED -> applyMute(scheduleOplusFollowup = true)
            Mode.IDLE -> Unit
        }
    }

    fun onPause() {
        isResumed = false
        cancelScheduledRunnables()
        NdefPayloadStore.unregisterCallbacks(ownerToken)
        deactivate()
    }

    fun release() {
        cancelScheduledRunnables()
        NdefPayloadStore.unregisterCallbacks(ownerToken)
        NdefPayloadStore.clear(ownerToken)
        mode = Mode.IDLE
        deactivate()
    }

    fun onUnexpectedTagIntent() {
        if (!isResumed || mode == Mode.IDLE) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastUnexpectedTagReapplyMs < UNEXPECTED_TAG_DEBOUNCE_MS) return
        lastUnexpectedTagReapplyMs = now
        Log.i(TAG, "NFC_UNEXPECTED_TAG_ABSORBED mode=$mode; reapplying discovery tech")
        when (mode) {
            Mode.BROADCASTING -> {
                if (!NdefPayloadStore.isHceSessionBusy(HCE_BUSY_GUARD_WINDOW_MS)) {
                    applyListenOnlyTech(quiet = false)
                }
            }
            Mode.PREPARING_MUTE, Mode.POST_READ_MUTED -> applyMuteTech()
            Mode.IDLE -> Unit
        }
    }

    private fun activate() {
        cancelScheduledRunnables()
        if (nfcAdapter == null || cardEmulation == null) {
            onLog("NFC未対応端末")
            return
        }
        enableForegroundDispatchIfNeeded()
        applyListenOnlyTech(quiet = false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && isOplusNfcDevice()) {
            val sinceResumeMs = SystemClock.elapsedRealtime() - lastResumeElapsedMs
            if (sinceResumeMs < OPLUS_STARTUP_SETTLE_MS) {
                val oneShot = Runnable {
                    oneShotReapplyRunnable = null
                    if (isResumed &&
                        mode == Mode.BROADCASTING &&
                        !NdefPayloadStore.isHceSessionBusy(HCE_BUSY_GUARD_WINDOW_MS)
                    ) {
                        applyListenOnlyTech(quiet = true)
                    }
                }
                oneShotReapplyRunnable = oneShot
                mainHandler.postDelayed(oneShot, OPLUS_REAPPLY_DELAY_MS)
            }

            val guard = object : Runnable {
                override fun run() {
                    if (!isResumed || mode != Mode.BROADCASTING) {
                        guardRunnable = null
                        return
                    }
                    if (!NdefPayloadStore.isHceSessionBusy(HCE_BUSY_GUARD_WINDOW_MS)) {
                        applyListenOnlyTech(quiet = true)
                    }
                    mainHandler.postDelayed(this, OPLUS_GUARD_INTERVAL_MS)
                }
            }
            guardRunnable = guard
            mainHandler.postDelayed(guard, OPLUS_GUARD_INTERVAL_MS)
        }
    }

    private fun applyListenOnlyTech(quiet: Boolean, updatePreferred: Boolean = !quiet) {
        val adapter = nfcAdapter ?: return
        val ce = cardEmulation ?: return
        val prefOk = if (updatePreferred) {
            runCatching {
                ce.setPreferredService(activity, ComponentName(activity, TapNdefHceService::class.java))
            }.getOrElse { e ->
                Log.e(TAG, "setPreferredService failed", e)
                false
            }
        } else {
            true
        }
        var discOk = "N/A"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            discOk = runCatching {
                adapter.setDiscoveryTechnology(
                    activity,
                    NfcAdapter.FLAG_READER_DISABLE,
                    NfcAdapter.FLAG_LISTEN_NFC_PASSIVE_A
                )
                discoveryOverridden = true
                "OK"
            }.getOrElse { e ->
                Log.e(TAG, "setDiscoveryTechnology failed", e)
                "ERR(${e.message})"
            }
        }
        if (!quiet) {
            val msg = "HCE_ACTIVE setPreferred=$prefOk discTech=$discOk"
            Log.i(TAG, msg)
            onLog(msg)
        }
    }

    private fun schedulePostReadMute(delayMs: Long) {
        pendingMuteRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            pendingMuteRunnable = null
            if (isBroadcasting) {
                muteListenAfterRead()
            }
        }
        pendingMuteRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun muteListenAfterRead() {
        cancelScheduledRunnables()
        mode = Mode.POST_READ_MUTED
        NdefPayloadStore.clear(ownerToken)
        runCatching { cardEmulation?.unsetPreferredService(activity) }

        val result = applyMute(scheduleOplusFollowup = true)
        val msg = "NFC_MUTED (Wallet誤起動防止) result=$result"
        Log.i(TAG, msg)
        onLog(msg)
        onMuted?.invoke()
    }

    private fun applyMute(scheduleOplusFollowup: Boolean): String {
        enableForegroundDispatchIfNeeded()
        val result = applyMuteTech()
        if (scheduleOplusFollowup &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            isOplusNfcDevice()
        ) {
            oneShotReapplyRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                oneShotReapplyRunnable = null
                if (isResumed && (mode == Mode.PREPARING_MUTE || mode == Mode.POST_READ_MUTED)) {
                    applyMuteTech()
                }
            }
            oneShotReapplyRunnable = r
            mainHandler.postDelayed(r, OPLUS_REAPPLY_DELAY_MS)
        }
        return result
    }

    private fun applyMuteTech(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return "N/A"
        }
        return runCatching {
            nfcAdapter?.setDiscoveryTechnology(
                activity,
                NfcAdapter.FLAG_READER_DISABLE,
                NfcAdapter.FLAG_LISTEN_DISABLE
            )
            discoveryOverridden = true
            "OK"
        }.getOrElse { e ->
            Log.e(TAG, "applyMuteTech failed", e)
            "ERR(${e.message})"
        }
    }

    private fun enableForegroundDispatchIfNeeded() {
        val adapter = nfcAdapter ?: return
        if (foregroundDispatchActive) return
        runCatching {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(
                activity,
                FOREGROUND_DISPATCH_REQ_CODE,
                Intent(activity, activity.javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                flags
            )
            adapter.enableForegroundDispatch(activity, pi, null, null)
            foregroundDispatchActive = true
        }.onFailure { e ->
            Log.w(TAG, "enableForegroundDispatch failed: ${e.message}")
        }
    }

    private fun disableForegroundDispatchIfNeeded() {
        if (!foregroundDispatchActive) return
        foregroundDispatchActive = false
        runCatching { nfcAdapter?.disableForegroundDispatch(activity) }
    }

    private fun cancelScheduledRunnables() {
        pendingMuteRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingMuteRunnable = null
        guardRunnable?.let { mainHandler.removeCallbacks(it) }
        guardRunnable = null
        oneShotReapplyRunnable?.let { mainHandler.removeCallbacks(it) }
        oneShotReapplyRunnable = null
    }

    private fun deactivate() {
        cancelScheduledRunnables()
        disableForegroundDispatchIfNeeded()
        runCatching { cardEmulation?.unsetPreferredService(activity) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && discoveryOverridden) {
            discoveryOverridden = false
            runCatching { nfcAdapter?.resetDiscoveryTechnology(activity) }
        }
    }
}
