package fun7772ei.taptoshare

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class P2pGroupInfo(
    val ssid: String,
    val passphrase: String,
    val frequency: Int,
    val goIp: String
)

data class P2pClientConnection(
    val goIp: String,
    val localP2pIpv4: String?,
    val connectMs: Long
)

class P2pController(context: Context) {
    companion object {
        private const val TAG = "TapToShare"
        private const val ALPHANUM = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
        private const val CALLBACK_TIMEOUT_MS = 2_000L
        private const val REMOVE_CALLBACK_TIMEOUT_MS = 2_500L
        private const val ACTION_TIMEOUT_MS = 8_000L
        private const val P2P_ENABLE_WAIT_MS = 1_500L
        private const val GROUP_REMOVE_WAIT_MS = 2_000L
        private val p2pMutex = Mutex()
    }

    private val appContext = context.applicationContext
    private val manager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val random = SecureRandom()

    @Volatile
    private var channel: WifiP2pManager.Channel? = null

    @Volatile
    private var channelDisconnected = false

    @Volatile
    private var closed = false

    @Volatile
    private var hasTouchedP2p = false

    private val channelListener = WifiP2pManager.ChannelListener {
        if (closed) return@ChannelListener
        channelDisconnected = true
        Log.w(TAG, "WifiP2p channel disconnected")
    }

    init {
        channel = manager?.initialize(appContext, Looper.getMainLooper(), channelListener)
    }

    val isSupported: Boolean
        get() = manager != null && (channel != null || !closed)

    private fun requireP2p(): Pair<WifiP2pManager, WifiP2pManager.Channel> {
        if (closed) {
            throw IllegalStateException("P2pController is already closed")
        }
        val mgr = manager ?: throw IllegalStateException("この端末は Wi-Fi Direct に対応していません")
        if (channel == null || channelDisconnected) {
            runCatching { channel?.close() }
            channelDisconnected = false
            channel = mgr.initialize(appContext, Looper.getMainLooper(), channelListener)
        }
        val ch = channel ?: throw IllegalStateException("Wi-Fi Direct の初期化に失敗しました")
        return mgr to ch
    }

    private suspend fun ensureP2pEnabled() {
        val filter = IntentFilter(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        val sticky = runCatching { appContext.registerReceiver(null, filter) }.getOrNull() ?: return
        val state = sticky.getIntExtra(
            WifiP2pManager.EXTRA_WIFI_STATE,
            WifiP2pManager.WIFI_P2P_STATE_ENABLED
        )
        if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) return

        val enabledSignal = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) {
                    val s = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    )
                    if (s == WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        enabledSignal.complete(Unit)
                    }
                }
            }
        }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        try {
            val ok = withTimeoutOrNull(P2P_ENABLE_WAIT_MS) {
                enabledSignal.await()
                true
            } ?: false
            if (!ok) {
                throw IllegalStateException("Wi-Fi Direct が無効になっています（Wi-Fi を一度オフ→オンして再試行してください）")
            }
        } finally {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    private suspend fun ensureNoActiveGroup(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        timeoutMs: Long = GROUP_REMOVE_WAIT_MS
    ) {
        val existingGroup = requestGroupInfoSuspend(mgr, ch)
        val existingInfo = requestConnectionInfoSuspend(mgr, ch)
        if (existingGroup != null || existingInfo?.groupFormed == true) {
            removeGroupWithLog(mgr, ch)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                delay(150)
                val g = requestGroupInfoSuspend(mgr, ch)
                val i = requestConnectionInfoSuspend(mgr, ch)
                if (g == null && i?.groupFormed != true) {
                    return
                }
            }
            Log.w(TAG, "Timed out waiting for existing P2P group teardown")
        } else {
            cancelConnectQuietly(mgr, ch)
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun createDirectGroup(): P2pGroupInfo = p2pMutex.withLock {
        hasTouchedP2p = true
        ensureP2pEnabled()
        var (mgr, ch) = requireP2p()
        ensureNoActiveGroup(mgr, ch)

        val suffix = randomChars(2)
        val ssid = "DIRECT-$suffix-TapShare"
        val pass = randomChars(10)

        val attempts: List<Pair<String, WifiP2pConfig?>> = listOf(
            "custom_auto" to WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(pass)
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                .enablePersistentMode(false)
                .build(),
            "custom_2ghz" to WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(pass)
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                .enablePersistentMode(false)
                .build(),
            "os_default" to null
        )

        var lastError: Exception? = null
        for ((index, attempt) in attempts.withIndex()) {
            val (label, config) = attempt
            try {
                callCreateGroup(mgr, ch, config)
                lastError = null
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "createGroup ($label) failed: ${e.message}")
                if (index < attempts.lastIndex) {
                    ensureNoActiveGroup(mgr, ch, timeoutMs = 1_500L)
                    delay(400)
                    val refreshed = requireP2p()
                    mgr = refreshed.first
                    ch = refreshed.second
                }
            }
        }

        if (lastError != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                if (lm?.isLocationEnabled == false) {
                    throw IllegalStateException(
                        "${lastError.message ?: "createGroup failed"}（一部端末では位置情報をオンにすると改善する場合があります）",
                        lastError
                    )
                }
            }
            throw lastError
        }

        withTimeout(10_000) {
            while (true) {
                val group = requestGroupInfoSuspend(mgr, ch)
                val info = requestConnectionInfoSuspend(mgr, ch)
                if (group != null && info != null && info.groupFormed) {
                    val actualSsid = group.networkName?.takeIf { it.isNotBlank() }
                    val actualPass = group.passphrase?.takeIf { it.isNotBlank() }
                    if (actualSsid != null && actualPass != null) {
                        val goIp = info.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                        val freq = group.frequency
                        Log.d(TAG, "P2P GO active freq=$freq")
                        return@withTimeout P2pGroupInfo(actualSsid, actualPass, freq, goIp)
                    }
                }
                delay(200)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun connectToDirectGroup(
        ssid: String,
        passphrase: String,
        frequency: Int = 0
    ): P2pClientConnection {
        hasTouchedP2p = true
        ensureP2pEnabled()
        val startMs = System.currentTimeMillis()
        val (mgr, ch) = p2pMutex.withLock {
            val pair = requireP2p()
            ensureNoActiveGroup(pair.first, pair.second)
            pair
        }

        val connectedSignal = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                    @Suppress("DEPRECATION")
                    val p2pInfo = intent.getParcelableExtra<WifiP2pInfo>(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                    if (p2pInfo?.groupFormed == true && p2pInfo.groupOwnerAddress != null) {
                        connectedSignal.complete(Unit)
                    }
                }
            }
        }

        val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)

        try {
            val primaryConfig = WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .enablePersistentMode(false)
                .apply {
                    if (frequency > 0) {
                        setGroupOperatingFrequency(frequency)
                    }
                }
                .build()

            try {
                callConnect(mgr, ch, primaryConfig)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "P2P connect attempt 1 failed: ${e.message}; cancelling & retrying without fixed frequency")
                cancelConnectQuietly(mgr, ch)
                delay(500)
                val fallbackConfig = WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(passphrase)
                    .enablePersistentMode(false)
                    .build()
                callConnect(mgr, ch, fallbackConfig)
            }

            return withTimeout(20_000) {
                while (true) {
                    val info = requestConnectionInfoSuspend(mgr, ch)
                    if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
                        val goIp = info.groupOwnerAddress!!.hostAddress ?: "192.168.49.1"
                        // Wait briefly for local p2p interface IP assignment
                        var localP2pIp = WifiStatusChecker.findP2pIpv4()
                        var tries = 0
                        while (localP2pIp == null && tries < 25) {
                            delay(100)
                            localP2pIp = WifiStatusChecker.findP2pIpv4()
                            tries++
                        }
                        val elapsed = System.currentTimeMillis() - startMs
                        Log.d(TAG, "P2P connected freq=$frequency in ${elapsed}ms")
                        return@withTimeout P2pClientConnection(goIp, localP2pIp, elapsed)
                    }
                    if (!connectedSignal.isCompleted) {
                        withTimeoutOrNull(200) { connectedSignal.await() }
                    } else {
                        delay(200)
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
        } finally {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }

    suspend fun cleanupGroup() {
        if (!hasTouchedP2p) return
        p2pMutex.withLock {
            if (closed) return@withLock
            val mgr = manager ?: return@withLock
            val ch = channel ?: return@withLock
            ensureNoActiveGroup(mgr, ch, timeoutMs = 1_500L)
            hasTouchedP2p = false
        }
    }

    fun close() {
        closed = true
        try {
            channel?.close()
        } catch (_: Exception) {
        }
        channel = null
    }

    @SuppressLint("MissingPermission")
    private suspend fun callCreateGroup(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        config: WifiP2pConfig?
    ) {
        val completed = withTimeoutOrNull(ACTION_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val listener = object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onFailure(reason: Int) {
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("createGroup failed reason=$reason"))
                        }
                    }
                }
                if (config != null) {
                    mgr.createGroup(ch, config, listener)
                } else {
                    mgr.createGroup(ch, listener)
                }
            }
        }
        if (completed == null) {
            channelDisconnected = true
            throw IllegalStateException("createGroup timed out")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun callConnect(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        config: WifiP2pConfig
    ) {
        val completed = withTimeoutOrNull(ACTION_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onFailure(reason: Int) {
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("connect failed reason=$reason"))
                        }
                    }
                })
            }
        }
        if (completed == null) {
            channelDisconnected = true
            throw IllegalStateException("connect timed out")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun cancelConnectQuietly(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel
    ) {
        val done = withTimeoutOrNull(CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                try {
                    mgr.cancelConnect(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onFailure(reason: Int) {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    })
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
        if (done == null) {
            channelDisconnected = true
            Log.w(TAG, "cancelConnect timed out")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun removeGroupWithLog(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel
    ) {
        val done = withTimeoutOrNull(REMOVE_CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                try {
                    mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onFailure(reason: Int) {
                            Log.w(TAG, "removeGroup failed reason=$reason")
                            if (cont.isActive) cont.resume(Unit)
                        }
                    })
                } catch (e: Exception) {
                    Log.w(TAG, "removeGroup threw: ${e.message}")
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
        if (done == null) {
            channelDisconnected = true
            Log.w(TAG, "removeGroup timed out")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestGroupInfoSuspend(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel
    ): WifiP2pGroup? {
        var timedOut = true
        val res = withTimeoutOrNull(CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                mgr.requestGroupInfo(ch) { group ->
                    timedOut = false
                    if (cont.isActive) cont.resume(group)
                }
            }
        }
        if (timedOut) {
            channelDisconnected = true
            Log.w(TAG, "requestGroupInfo timed out")
        }
        return res
    }

    private suspend fun requestConnectionInfoSuspend(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel
    ): WifiP2pInfo? {
        var timedOut = true
        val res = withTimeoutOrNull(CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                mgr.requestConnectionInfo(ch) { info ->
                    timedOut = false
                    if (cont.isActive) cont.resume(info)
                }
            }
        }
        if (timedOut) {
            channelDisconnected = true
            Log.w(TAG, "requestConnectionInfo timed out")
        }
        return res
    }

    private fun randomChars(len: Int): String {
        return buildString(len) {
            repeat(len) {
                append(ALPHANUM[random.nextInt(ALPHANUM.length)])
            }
        }
    }
}
