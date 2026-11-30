package fun7772ei.taptoshare

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream

class TransferProtocolTest {

    @Test
    fun privateIpv4AndPortValidation() {
        assertTrue(NetworkAddressValidator.isPrivateIpv4("10.0.0.1"))
        assertTrue(NetworkAddressValidator.isPrivateIpv4("172.16.0.1"))
        assertTrue(NetworkAddressValidator.isPrivateIpv4("172.31.255.254"))
        assertTrue(NetworkAddressValidator.isPrivateIpv4("192.168.1.10"))
        assertTrue(NetworkAddressValidator.isPrivateIpv4("192.168.49.1"))

        assertFalse(NetworkAddressValidator.isPrivateIpv4("8.8.8.8"))
        assertFalse(NetworkAddressValidator.isPrivateIpv4("172.15.0.1"))
        assertFalse(NetworkAddressValidator.isPrivateIpv4("172.32.0.1"))
        assertFalse(NetworkAddressValidator.isPrivateIpv4("127.0.0.1"))
        assertFalse(NetworkAddressValidator.isPrivateIpv4("169.254.1.1"))
        assertFalse(NetworkAddressValidator.isPrivateIpv4("example.com"))
        assertFalse(NetworkAddressValidator.isPrivateIpv4("192.168.1.999"))
        assertFalse(NetworkAddressValidator.isPrivateIpv4(null))

        assertTrue(NetworkAddressValidator.isValidPort(1))
        assertTrue(NetworkAddressValidator.isValidPort(65535))
        assertFalse(NetworkAddressValidator.isValidPort(0))
        assertFalse(NetworkAddressValidator.isValidPort(-1))
        assertFalse(NetworkAddressValidator.isValidPort(65536))
    }

    @Test
    fun tapPayloadV2JsonRoundTrip() {
        val keyB64 = ChunkCrypto.encodeKeyBase64Url(ChunkCrypto.generateKeyBytes())
        val original = TapPayload(
            v = 2,
            t = "file",
            s = "Android Device",
            cnt = 3,
            total = 12345678L,
            preview = "photo1.jpg",
            tok = "abcd1234ef567890",
            key = keyB64,
            lanIp = "192.168.1.10",
            port = 41234,
            p2pSsid = "DIRECT-XY-TapShare",
            p2pPass = "Pass123456",
            p2pIp = "192.168.49.1",
            p2pFreq = 5180,
            forceP2p = true
        )

        val parsed = TapPayload.fromJson(original.toJson())
        assertEquals(original, parsed)
    }

    @Test
    fun multiFileEncryptedBatchRoundTripAndDoneAck() = runBlocking {
        val keyBytes = ChunkCrypto.generateKeyBytes()
        val file1 = "hello-text".toByteArray(Charsets.UTF_8)
        val file2 = ByteArray(150_000) { (it * 13 + 7).toByte() }
        val file3 = ByteArray(0)

        val payloads = listOf(file1, file2, file3)
        val items = listOf(
            SharedItem(name = "note.txt", relativeDir = "MyFolder", size = file1.size.toLong(), mime = "text/plain"),
            SharedItem(name = "photo.bin", relativeDir = "MyFolder/Sub", size = file2.size.toLong(), mime = "application/octet-stream"),
            SharedItem(name = "empty.dat", relativeDir = "", size = 0L, mime = "application/octet-stream")
        )

        val doneSignal = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val server = LocalFileServer(
            items = items,
            token = "tok-unit-123",
            keyBytes = keyBytes,
            isLargeText = false,
            streamOpener = { item ->
                val idx = items.indexOf(item)
                ByteArrayInputStream(payloads[idx])
            },
            onClientDone = { remote -> doneSignal.complete(remote) }
        )

        val port = server.start(scope)
        try {
            val receivedBuffers = mutableListOf<Pair<ManifestItem, ByteArray>>()
            val result = LocalFileClient.downloadBatch(
                host = "127.0.0.1",
                port = port,
                token = "tok-unit-123",
                keyBytes = keyBytes,
                bindLocalIp = null,
                routeName = "LAN",
                connectTimeoutMs = 3000
            ) { manifestItem, writer ->
                val baos = ByteArrayOutputStream()
                val n = writer(baos)
                receivedBuffers.add(manifestItem to baos.toByteArray())
                n to manifestItem.name
            }

            assertEquals("LAN", result.route)
            assertEquals(3, result.manifest.items.size)
            assertEquals("MyFolder", receivedBuffers[0].first.relativeDir)
            assertEquals("MyFolder/Sub", receivedBuffers[1].first.relativeDir)
            assertArrayEquals(file1, receivedBuffers[0].second)
            assertArrayEquals(file2, receivedBuffers[1].second)
            assertArrayEquals(file3, receivedBuffers[2].second)

            val remoteAck = withTimeout(3000) { doneSignal.await() }
            assertTrue(remoteAck.isNotBlank())
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun tapPayloadLanOnlyJsonRoundTrip() {
        val keyB64 = ChunkCrypto.encodeKeyBase64Url(ChunkCrypto.generateKeyBytes())
        val original = TapPayload(
            v = 2,
            t = "file",
            s = "Android Device",
            cnt = 1,
            total = 2048L,
            preview = "image.jpg",
            tok = "lanonlytoken1234",
            key = keyB64,
            lanIp = "192.168.11.20",
            port = 40001,
            p2pSsid = null,
            p2pPass = null,
            p2pIp = null,
            p2pFreq = 0,
            forceP2p = false
        )

        val parsed = TapPayload.fromJson(original.toJson())
        assertEquals(original, parsed)
    }

    @Test
    fun ndefPayloadStoreHceSessionBusyTracking() {
        NdefPayloadStore.resetHceSessionState()
        val base = 10_000_000_000L
        assertFalse(NdefPayloadStore.isHceSessionBusy(nowNanos = base))

        NdefPayloadStore.markHceSessionActive(nowNanos = base)
        assertTrue(NdefPayloadStore.isHceSessionBusy(nowNanos = base + 100_000_000L))
        assertTrue(NdefPayloadStore.isHceSessionBusy(nowNanos = base + 1_400_000_000L))
        assertFalse(NdefPayloadStore.isHceSessionBusy(nowNanos = base + 1_600_000_000L))

        NdefPayloadStore.markHceSessionInactive(nowNanos = base + 2_000_000_000L)
        assertTrue(NdefPayloadStore.isHceSessionBusy(recentWindowMs = 600L, nowNanos = base + 2_300_000_000L))
        assertFalse(NdefPayloadStore.isHceSessionBusy(recentWindowMs = 600L, nowNanos = base + 2_700_000_000L))
    }

    @Test
    fun localFileServerStopAbortsActiveClientImmediately() = runBlocking {
        val keyBytes = ChunkCrypto.generateKeyBytes()
        val totalSize = 512 * 1024L
        val items = listOf(
            SharedItem(
                name = "stream.bin",
                relativeDir = "",
                size = totalSize,
                mime = "application/octet-stream"
            )
        )
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut, 65536)
        val clientStreaming = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val serverAbortedCallbackFired = CompletableDeferred<String>()
        val server = LocalFileServer(
            items = items,
            token = "tok-abort-test",
            keyBytes = keyBytes,
            isLargeText = false,
            streamOpener = { pipeIn },
            onClientAborted = { reason -> serverAbortedCallbackFired.complete(reason) }
        )

        val port = server.start(scope)
        val producerJob = scope.launch {
            runCatching {
                pipeOut.write(ByteArray(1024))
                pipeOut.flush()
            }
        }
        val clientFailure = CompletableDeferred<Throwable>()
        val clientJob = scope.launch {
            try {
                LocalFileClient.downloadBatch(
                    host = "127.0.0.1",
                    port = port,
                    token = "tok-abort-test",
                    keyBytes = keyBytes,
                    bindLocalIp = null,
                    routeName = "LAN",
                    connectTimeoutMs = 3000
                ) { _, writer ->
                    clientStreaming.complete(Unit)
                    val out = ByteArrayOutputStream()
                    val n = writer(out)
                    n to Unit
                }
            } catch (t: Throwable) {
                clientFailure.complete(t)
            }
        }

        try {
            withTimeout(2000) { clientStreaming.await() }
            delay(50)
            assertTrue(server.hasActiveClients())
            server.stop()
            assertFalse(server.hasActiveClients())

            val err = withTimeout(2000) { clientFailure.await() }
            assertTrue("Expected IOException on client abort, got $err", err is IOException)
            assertFalse("server.stop() should not trigger onClientAborted", serverAbortedCallbackFired.isCompleted)
        } finally {
            producerJob.cancel()
            clientJob.cancel()
            runCatching { pipeOut.close() }
            runCatching { pipeIn.close() }
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun localFileServerReportsClientAbortOnReceiverCancel() = runBlocking {
        val keyBytes = ChunkCrypto.generateKeyBytes()
        val totalSize = 64L * 1024L * 1024L
        val items = listOf(
            SharedItem(
                name = "large.bin",
                relativeDir = "",
                size = totalSize,
                mime = "application/octet-stream",
                syntheticBytes = totalSize
            )
        )
        val abortedSignal = CompletableDeferred<String>()
        val writingStarted = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val server = LocalFileServer(
            items = items,
            token = "tok-client-cancel",
            keyBytes = keyBytes,
            isLargeText = false,
            streamOpener = { item -> SyntheticByteInputStream(item.syntheticBytes) },
            onClientAborted = { reason -> abortedSignal.complete(reason) }
        )

        val port = server.start(scope)
        val clientJob = scope.launch {
            LocalFileClient.downloadBatch(
                host = "127.0.0.1",
                port = port,
                token = "tok-client-cancel",
                keyBytes = keyBytes,
                bindLocalIp = null,
                routeName = "LAN",
                connectTimeoutMs = 3000
            ) { _, writer ->
                val slowOut = object : java.io.OutputStream() {
                    override fun write(b: Int) {
                        writingStarted.complete(Unit)
                        Thread.sleep(25)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        writingStarted.complete(Unit)
                        Thread.sleep(25)
                    }
                }
                val n = writer(slowOut)
                n to Unit
            }
        }

        try {
            withTimeout(2000) { writingStarted.await() }
            delay(50)
            clientJob.cancel()
            val reason = withTimeout(2500) { abortedSignal.await() }
            assertTrue(reason.isNotBlank())
        } finally {
            clientJob.cancel()
            server.stop()
            scope.cancel()
        }
    }
}

private class SyntheticByteInputStream(private var remaining: Long) : java.io.InputStream() {
    private val buf = ByteArray(65536) { 0x42 }
    override fun read(): Int {
        if (remaining <= 0L) return -1
        remaining--
        return 0x42
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0L) return -1
        val count = minOf(len.toLong(), remaining).toInt()
        var done = 0
        while (done < count) {
            val chunk = minOf(count - done, buf.size)
            System.arraycopy(buf, 0, b, off + done, chunk)
            done += chunk
        }
        remaining -= count
        return count
    }
}
