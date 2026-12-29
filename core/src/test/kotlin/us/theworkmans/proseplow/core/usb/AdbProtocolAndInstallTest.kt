package us.theworkmans.proseplow.core.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.Base64

class AdbProtocolAndInstallTest {

    @Test
    fun handshakePerformsTwoStepRsaAuthAndSplits24ByteHeadersFromPayloads() {
        val fakeAdbd = ScriptedFakeAdbd(peerMaxData = 256 * 1024)
        var awaitingAuthCalled = false

        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(fakeAdbd).use { conn ->
                conn.connect(
                    rsaKey = rsaKey,
                    onAwaitingAuthorization = { awaitingAuthCalled = true },
                )
                assertTrue("UI must be notified when waiting for Allow USB debugging?", awaitingAuthCalled)
                assertEquals(256 * 1024, conn.negotiatedMaxData)
                assertEquals(AdbWire.A_VERSION_SKIP_CHECKSUM, conn.peerVersion)
                assertTrue(fakeAdbd.verifiedSignatureWithTransferredPublicKey)
            }
        }

        // Verify the exact USB bulk-transfer framing:
        // Packet 1 (CNXN): 24-byte header block + payload block
        // Packet 2 (AUTH_SIGNATURE): 24-byte header block + 256-byte signature block
        // Packet 3 (AUTH_RSAPUBLICKEY): 24-byte header block + null-terminated Base64 key block
        assertEquals(6, fakeAdbd.recordedHostWriteBlocks.size)
        assertEquals(24, fakeAdbd.recordedHostWriteBlocks[0].size)
        assertTrue(fakeAdbd.recordedHostWriteBlocks[1].isNotEmpty())
        assertEquals(24, fakeAdbd.recordedHostWriteBlocks[2].size)
        assertEquals(256, fakeAdbd.recordedHostWriteBlocks[3].size)
        assertEquals(24, fakeAdbd.recordedHostWriteBlocks[4].size)
        assertEquals(0.toByte(), fakeAdbd.recordedHostWriteBlocks[5].last())
    }

    @Test
    fun negotiatesLegacy4096MaxDataAnd1MiBPeerCapAndStreamsMultiSliceApkWithFlowControl() {
        val baseApk = ByteArray(11_500) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val splitApk = ByteArray(6_123) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val fakeAdbd = ScriptedFakeAdbd(
            peerMaxData = 4096,
            peerVersion = AdbWire.A_VERSION_MIN,
            knownKeyAlreadyAuthorised = true,
        )
        val progressEvents = ArrayList<Pair<Long, Long>>()
        var committingCalled = false

        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(fakeAdbd).use { conn ->
                conn.connect(rsaKey)
                assertEquals(4096, conn.negotiatedMaxData)
                assertEquals(AdbWire.A_VERSION_MIN, conn.peerVersion)

                val outcome = AdbApkInstaller.install(
                    connection = conn,
                    slices = listOf(
                        ApkSlice(baseApk.size.toLong()) { ByteArrayInputStream(baseApk) },
                        ApkSlice(splitApk.size.toLong()) { ByteArrayInputStream(splitApk) },
                    ),
                    onProgress = { sent, total -> progressEvents += sent to total },
                    onCommitting = { committingCalled = true },
                )
                assertEquals(AdbInstallResult.Success, outcome)
            }
        }

        assertTrue(committingCalled)
        assertEquals(listOf("4281"), fakeAdbd.committedSessions)
        assertTrue(fakeAdbd.abandonedSessions.isEmpty())
        assertArrayEquals(baseApk, fakeAdbd.receivedInstallSlices["0_proseplow.apk"])
        assertArrayEquals(splitApk, fakeAdbd.receivedInstallSlices["1_proseplow.apk"])
        assertTrue("Every A_WRTE chunk respected the 4,096-byte peer maxdata", fakeAdbd.maxObservedWritePayload <= 4096)
        val expectedTotal = (baseApk.size + splitApk.size).toLong()
        assertEquals(0L to expectedTotal, progressEvents.first())
        assertEquals(expectedTotal to expectedTotal, progressEvents.last())

        // Also check that a 1 MiB peer maxdata is capped to HOST_MAX_DATA (256 KiB).
        val modernAdbd = ScriptedFakeAdbd(peerMaxData = 1024 * 1024, knownKeyAlreadyAuthorised = true)
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(modernAdbd).use { conn ->
                conn.connect(rsaKey)
                assertEquals(AdbWire.HOST_MAX_DATA, conn.negotiatedMaxData)
            }
        }
    }

    @Test
    fun midStreamErrorAndUserCancellationRunInstallAbandonAndClassifyFailures() {
        // 1. User cancellation mid-stream runs install-abandon.
        val apkBytes = ByteArray(20_000) { it.toByte() }
        val cancelAdbd = ScriptedFakeAdbd(peerMaxData = 4096, knownKeyAlreadyAuthorised = true)
        var chunksChecked = 0
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(cancelAdbd).use { conn ->
                conn.connect(rsaKey)
                val res = AdbApkInstaller.install(
                    connection = conn,
                    slices = listOf(ApkSlice(apkBytes.size.toLong()) { ByteArrayInputStream(apkBytes) }),
                    checkCancelled = {
                        chunksChecked++
                        if (chunksChecked > 6) throw AdbCancelledException()
                    },
                )
                assertEquals(AdbInstallResult.Cancelled, res)
            }
        }
        assertEquals(listOf("4281"), cancelAdbd.abandonedSessions)
        assertTrue(cancelAdbd.committedSessions.isEmpty())

        // 2. Mid-stream write failure runs install-abandon and classifies storage full.
        val fullAdbd = ScriptedFakeAdbd(
            peerMaxData = 4096,
            knownKeyAlreadyAuthorised = true,
            installWriteResponse = "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE: Free space needed]\n",
        )
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(fullAdbd).use { conn ->
                conn.connect(rsaKey)
                val res = AdbApkInstaller.install(
                    connection = conn,
                    slices = listOf(ApkSlice(apkBytes.size.toLong()) { ByteArrayInputStream(apkBytes) }),
                )
                assertTrue(res is AdbInstallResult.Failure)
                assertEquals(
                    AdbInstallFailureReason.INSUFFICIENT_STORAGE,
                    (res as AdbInstallResult.Failure).reason,
                )
            }
        }
        assertEquals(listOf("4281"), fullAdbd.abandonedSessions)

        // 3. Commit signature conflict is surfaced cleanly without double-abandoning after commit.
        val sigAdbd = ScriptedFakeAdbd(
            peerMaxData = 16 * 1024,
            knownKeyAlreadyAuthorised = true,
            installCommitResponse = "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Package signatures do not match]\n",
        )
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(sigAdbd).use { conn ->
                conn.connect(rsaKey)
                val res = AdbApkInstaller.install(
                    connection = conn,
                    slices = listOf(ApkSlice(apkBytes.size.toLong()) { ByteArrayInputStream(apkBytes) }),
                )
                assertTrue(res is AdbInstallResult.Failure)
                assertEquals(
                    AdbInstallFailureReason.SIGNATURE_CONFLICT,
                    (res as AdbInstallResult.Failure).reason,
                )
            }
        }
        assertTrue(sigAdbd.abandonedSessions.isEmpty())
    }

    @Test
    fun syncPushValidatesPpbHeaderStreams64KiBDataChunksAndHandlesFail() {
        val backupBytes = buildValidPpbBundleBytes(extraCiphertextBytes = 150_000)
        val fakeAdbd = ScriptedFakeAdbd(peerMaxData = 256 * 1024, knownKeyAlreadyAuthorised = true)
        val progress = ArrayList<Pair<Long, Long>>()

        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(fakeAdbd).use { conn ->
                conn.connect(rsaKey)
                val pushedName = AdbSyncPush.pushEncryptedBackup(
                    connection = conn,
                    fileName = "../my backup (2026)!.proseplow",
                    totalBytes = backupBytes.size.toLong(),
                    mtimeSeconds = 1_766_900_000,
                    openStream = { ByteArrayInputStream(backupBytes) },
                    onProgress = { sent, total -> progress += sent to total },
                )
                assertEquals("my-backup-2026.proseplow", pushedName)
            }
        }

        assertEquals("/sdcard/Download/my-backup-2026.proseplow,33188", fakeAdbd.lastSyncSendSpec)
        assertEquals(1_766_900_000, fakeAdbd.lastSyncDoneMtime)
        assertTrue(fakeAdbd.sawSyncQuit)
        assertTrue("SYNC DATA sub-chunks must never exceed 64 KiB", fakeAdbd.maxObservedSyncDataChunk <= 64 * 1024)
        assertArrayEquals(backupBytes, fakeAdbd.receivedSyncFileBytes)
        assertEquals(backupBytes.size.toLong() to backupBytes.size.toLong(), progress.last())

        // Plaintext / non-PPB file MUST be rejected BEFORE any sync: stream is opened!
        val plainText = "Not an encrypted Prose Plow backup file at all!!".repeat(5).toByteArray(Charsets.UTF_8)
        val untouchedAdbd = ScriptedFakeAdbd(peerMaxData = 256 * 1024, knownKeyAlreadyAuthorised = true)
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(untouchedAdbd).use { conn ->
                conn.connect(rsaKey)
                assertThrows(InvalidPpbBackupException::class.java) {
                    AdbSyncPush.pushEncryptedBackup(
                        connection = conn,
                        fileName = "notes.txt",
                        totalBytes = plainText.size.toLong(),
                        mtimeSeconds = 100,
                        openStream = { ByteArrayInputStream(plainText) },
                    )
                }
            }
        }
        assertEquals("No sync: stream may be opened for a non-PPB file", null, untouchedAdbd.lastSyncSendSpec)

        // Peer SYNC FAIL response is parsed and surfaced cleanly.
        val failAdbd = ScriptedFakeAdbd(
            peerMaxData = 256 * 1024,
            knownKeyAlreadyAuthorised = true,
            syncFailMessage = "No space left on device",
        )
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(failAdbd).use { conn ->
                conn.connect(rsaKey)
                val err = assertThrows(AdbSyncFailedException::class.java) {
                    AdbSyncPush.pushEncryptedBackup(
                        connection = conn,
                        fileName = "prose-plow-backup.proseplow",
                        totalBytes = backupBytes.size.toLong(),
                        mtimeSeconds = 100,
                        openStream = { ByteArrayInputStream(backupBytes) },
                    )
                }
                assertEquals("No space left on device", err.peerMessage)
            }
        }
    }

    @Test
    fun adversarialPeerPacketsAreRejectedWithinBounds() {
        // 1. Bad magic in 24-byte header.
        val badMagic = AdbPacketHeader(
            command = AdbWire.A_CNXN,
            arg0 = AdbWire.A_VERSION_SKIP_CHECKSUM.toInt(),
            arg1 = 4096,
            dataLength = 0,
            dataCheck = 0,
            magic = 0x12345678,
        ).encode()
        assertThrows(AdbProtocolException::class.java) {
            AdbPacketHeader.decodeAndValidate(badMagic)
        }

        // 2. Oversized data_length (> 1 MiB and negative/unsigned >= 2 GiB) rejected before allocation.
        val over1MiB = AdbPacketHeader(
            command = AdbWire.A_WRTE,
            arg0 = 1,
            arg1 = 1,
            dataLength = AdbWire.MAX_ACCEPTED_PAYLOAD + 1,
            dataCheck = 0,
        ).encode()
        assertThrows(AdbProtocolException::class.java) {
            AdbPacketHeader.decodeAndValidate(over1MiB)
        }
        val negativeLen = AdbPacketHeader(
            command = AdbWire.A_WRTE,
            arg0 = 1,
            arg1 = 1,
            dataLength = -1,
            dataCheck = 0,
        ).encode()
        assertThrows(AdbProtocolException::class.java) {
            AdbPacketHeader.decodeAndValidate(negativeLen)
        }

        // 3. Bad payload checksum on legacy 0x01000000 peer rejected.
        val badChecksumAdbd = ScriptedFakeAdbd(
            peerVersion = AdbWire.A_VERSION_MIN,
            corruptChecksums = true,
            knownKeyAlreadyAuthorised = true,
        )
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(badChecksumAdbd).use { conn ->
                assertThrows(AdbProtocolException::class.java) {
                    conn.connect(rsaKey)
                }
            }
        }

        // 4. Infinite AUTH_TOKEN loop capped at 2 tokens.
        val loopAuthAdbd = ScriptedFakeAdbd(infiniteAuthLoop = true)
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(loopAuthAdbd).use { conn ->
                assertThrows(AdbUnauthorizedException::class.java) {
                    conn.connect(rsaKey)
                }
            }
        }

        // 5. Malformed / shell-injection session ID from untrusted peer rejected before install-write.
        val maliciousSessionAdbd = ScriptedFakeAdbd(
            knownKeyAlreadyAuthorised = true,
            installCreateResponse = "Success: created install session [99; id]\n",
        )
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(maliciousSessionAdbd).use { conn ->
                conn.connect(rsaKey)
                val res = AdbApkInstaller.install(
                    connection = conn,
                    slices = listOf(ApkSlice(64L) { ByteArrayInputStream(ByteArray(64)) }),
                )
                assertTrue(res is AdbInstallResult.Failure)
                assertEquals(AdbInstallFailureReason.PROTOCOL_OR_IO, (res as AdbInstallResult.Failure).reason)
            }
        }
        assertTrue(maliciousSessionAdbd.receivedInstallSlices.isEmpty())

        // 6. Unexpected A_CLSE mid-stream during install-write abandons session cleanly.
        val abruptCloseAdbd = ScriptedFakeAdbd(
            peerMaxData = 4096,
            knownKeyAlreadyAuthorised = true,
            closeInstallWriteAbruptly = true,
        )
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(abruptCloseAdbd).use { conn ->
                conn.connect(rsaKey)
                val res = AdbApkInstaller.install(
                    connection = conn,
                    slices = listOf(ApkSlice(12_000L) { ByteArrayInputStream(ByteArray(12_000)) }),
                )
                assertTrue(res is AdbInstallResult.Failure)
            }
        }
        assertEquals(listOf("4281"), abruptCloseAdbd.abandonedSessions)

        // 7. Endless 0-byte A_WRTE flood on an open stream is bounded and rejected.
        val emptyWriteFloodAdbd = ScriptedFakeAdbd(
            knownKeyAlreadyAuthorised = true,
            floodZeroByteWritesOnCreate = AdbWire.MAX_CONTROL_PACKETS + 4,
        )
        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(emptyWriteFloodAdbd).use { conn ->
                conn.connect(rsaKey)
                assertThrows(AdbProtocolException::class.java) {
                    conn.runShellCommand("cmd package install-create -S 64")
                }
            }
        }
    }

    @Test
    fun slowPostWriteFsyncAndSyncDoneFlushExceedingPacketTimeoutSucceedWithinExtendedTimeouts() {
        // Short 40 ms packetTimeoutMillis with 10 ms polling slices; peer delays post-write fsync
        // and SYNC DONE status by 12 read polls (120 ms = 3x packetTimeoutMillis), well within the
        // extended commit / DONE storage-flush timeouts.
        val apkBytes = ByteArray(8_192) { (it * 7 + 1).toByte() }
        val backupBytes = buildValidPpbBundleBytes(extraCiphertextBytes = 4_096)
        val slowFlushAdbd = ScriptedFakeAdbd(
            peerMaxData = 4096,
            knownKeyAlreadyAuthorised = true,
            emptyReadsBeforeInstallCreateReply = 12,
            emptyReadsBeforeInstallWriteReply = 12,
            emptyReadsBeforeSyncDoneReply = 12,
        )

        AdbRsaKey.generate().use { rsaKey ->
            AdbConnection(
                channel = slowFlushAdbd,
                packetTimeoutMillis = 40L,
                authTimeoutMillis = 200L,
                pollSliceMillis = 10,
            ).use { conn ->
                conn.connect(rsaKey)

                val installOutcome = AdbApkInstaller.install(
                    connection = conn,
                    slices = listOf(ApkSlice(apkBytes.size.toLong()) { ByteArrayInputStream(apkBytes) }),
                    commitTimeoutMillis = 500L,
                )
                assertEquals(AdbInstallResult.Success, installOutcome)
                assertTrue(slowFlushAdbd.abandonedSessions.isEmpty())

                val pushed = AdbSyncPush.pushEncryptedBackup(
                    connection = conn,
                    fileName = "slow-flush.proseplow",
                    totalBytes = backupBytes.size.toLong(),
                    mtimeSeconds = 1_766_900_000,
                    openStream = { ByteArrayInputStream(backupBytes) },
                    doneTimeoutMillis = 500L,
                )
                assertEquals("slow-flush.proseplow", pushed)
                assertArrayEquals(backupBytes, slowFlushAdbd.receivedSyncFileBytes)
            }
        }
    }

    private fun buildValidPpbBundleBytes(extraCiphertextBytes: Int): ByteArray {
        val out = ByteArray(PpbBackupValidator.HEADER_BYTES + extraCiphertextBytes)
        out[0] = 'P'.code.toByte()
        out[1] = 'P'.code.toByte()
        out[2] = 'B'.code.toByte()
        out[3] = PpbBackupValidator.VERSION_V1
        out[4] = PpbBackupValidator.FLAG_REQUIRES_EXPORT_KEY
        ByteBuffer.wrap(out, 5, 12).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(PpbBackupValidator.DEFAULT_MIN_MEMORY_KIB)
            putInt(3)
            putInt(1)
        }
        for (i in 17 until out.size) {
            out[i] = ((i * 29 + 11) and 0xFF).toByte()
        }
        assertTrue(PpbBackupValidator.isValidHeader(out))
        return out
    }

    /**
     * In-memory fake `adbd` USB device speaking the real 24-byte ADB transport protocol over
     * [AdbBulkChannel].
     */
    private class ScriptedFakeAdbd(
        private val peerMaxData: Int = 256 * 1024,
        private val peerVersion: UInt = AdbWire.A_VERSION_SKIP_CHECKSUM,
        private val knownKeyAlreadyAuthorised: Boolean = false,
        private val infiniteAuthLoop: Boolean = false,
        private val corruptChecksums: Boolean = false,
        private val installCreateResponse: String = "Success: created install session [4281]\n",
        private val installWriteResponse: String = "Success: streamed bytes\n",
        private val installCommitResponse: String = "Success\n",
        private val closeInstallWriteAbruptly: Boolean = false,
        private val syncFailMessage: String? = null,
        private val floodZeroByteWritesOnCreate: Int = 0,
        private val emptyReadsBeforeInstallCreateReply: Int = 0,
        private val emptyReadsBeforeInstallWriteReply: Int = 0,
        private val emptyReadsBeforeSyncDoneReply: Int = 0,
    ) : AdbBulkChannel {

        val recordedHostWriteBlocks = ArrayList<ByteArray>()
        val receivedInstallSlices = LinkedHashMap<String, ByteArray>()
        val committedSessions = ArrayList<String>()
        val abandonedSessions = ArrayList<String>()

        var verifiedSignatureWithTransferredPublicKey: Boolean = false
        var maxObservedWritePayload: Int = 0
        var lastSyncSendSpec: String? = null
        var lastSyncDoneMtime: Int = -1
        var sawSyncQuit: Boolean = false
        var maxObservedSyncDataChunk: Int = 0
        var receivedSyncFileBytes: ByteArray = ByteArray(0)

        private val toHostBytes = ArrayDeque<ByteArray>()
        private var currentHostReadBlock: ByteArray? = null
        private var currentHostReadPos: Int = 0

        private var pendingHeaderFromHost: AdbPacketHeader? = null
        private var firstTokenSent = ByteArray(20) { (0x31 + it).toByte() }
        private var secondTokenSent = ByteArray(20) { (0x61 + it).toByte() }
        private var capturedSignature: ByteArray? = null

        private var nextRemoteStreamId: Int = 100
        private val openStreams = HashMap<Int, FakeRemoteStream>()

        private sealed interface FakeRemoteStream {
            class ExecInstallWrite(
                val remoteId: Int,
                val localId: Int,
                val expectedBytes: Long,
                val sliceName: String,
                val buffer: ByteArrayOutputStream = ByteArrayOutputStream(),
            ) : FakeRemoteStream

            class SyncStream(
                val remoteId: Int,
                val localId: Int,
                val rawIn: ByteArrayOutputStream = ByteArrayOutputStream(),
                var consumedOffset: Int = 0,
                val fileBytes: ByteArrayOutputStream = ByteArrayOutputStream(),
            ) : FakeRemoteStream
        }

        override fun writeBlock(buffer: ByteArray, offset: Int, length: Int) {
            val copy = buffer.copyOfRange(offset, offset + length)
            recordedHostWriteBlocks += copy

            val awaitingPayloadFor = pendingHeaderFromHost
            if (awaitingPayloadFor == null) {
                val header = AdbPacketHeader.decodeAndValidate(copy)
                if (header.dataLength == 0) {
                    handleHostPacket(AdbPacket(header, ByteArray(0)))
                } else {
                    pendingHeaderFromHost = header
                }
            } else {
                assertEquals(awaitingPayloadFor.dataLength, copy.size)
                if (peerVersion < AdbWire.A_VERSION_SKIP_CHECKSUM) {
                    assertEquals(AdbWire.payloadChecksum(copy), awaitingPayloadFor.dataCheck)
                }
                pendingHeaderFromHost = null
                handleHostPacket(AdbPacket(awaitingPayloadFor, copy))
            }
        }

        override fun readSome(dest: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
            var block = currentHostReadBlock
            while (block == null || currentHostReadPos >= block.size) {
                val next = toHostBytes.pollFirst() ?: return 0
                if (next.isEmpty()) {
                    // Empty sentinel represents one simulated USB bulk read poll timeout (0 bytes).
                    currentHostReadBlock = null
                    currentHostReadPos = 0
                    return 0
                }
                block = next
                currentHostReadBlock = next
                currentHostReadPos = 0
            }
            val take = minOf(length, block.size - currentHostReadPos)
            block.copyInto(dest, offset, currentHostReadPos, currentHostReadPos + take)
            currentHostReadPos += take
            return take
        }

        override fun close() = Unit

        private fun handleHostPacket(packet: AdbPacket) {
            when (packet.command) {
                AdbWire.A_CNXN -> {
                    enqueueToHost(AdbWire.A_AUTH, AdbWire.ADB_AUTH_TOKEN, 0, firstTokenSent)
                }
                AdbWire.A_AUTH -> {
                    when (packet.arg0) {
                        AdbWire.ADB_AUTH_SIGNATURE -> {
                            capturedSignature = packet.payload
                            if (knownKeyAlreadyAuthorised && !infiniteAuthLoop) {
                                enqueueCnxn()
                            } else {
                                enqueueToHost(AdbWire.A_AUTH, AdbWire.ADB_AUTH_TOKEN, 0, secondTokenSent)
                            }
                        }
                        AdbWire.ADB_AUTH_RSAPUBLICKEY -> {
                            if (infiniteAuthLoop) {
                                enqueueToHost(AdbWire.A_AUTH, AdbWire.ADB_AUTH_TOKEN, 0, secondTokenSent)
                                return
                            }
                            verifyTransferredPublicKeyAndFirstSignature(packet.payload)
                            enqueueCnxn()
                        }
                    }
                }
                AdbWire.A_OPEN -> {
                    val localId = packet.arg0
                    val service = packet.payload.toString(Charsets.UTF_8).trimEnd('\u0000')
                    val remoteId = nextRemoteStreamId++
                    enqueueToHost(AdbWire.A_OKAY, remoteId, localId, ByteArray(0))
                    handleOpenService(localId, remoteId, service)
                }
                AdbWire.A_WRTE -> {
                    maxObservedWritePayload = maxOf(maxObservedWritePayload, packet.payload.size)
                    val remoteId = packet.arg1
                    val stream = openStreams[remoteId] ?: return
                    when (stream) {
                        is FakeRemoteStream.ExecInstallWrite -> {
                            if (closeInstallWriteAbruptly) {
                                openStreams.remove(remoteId)
                                enqueueToHost(AdbWire.A_CLSE, remoteId, stream.localId, ByteArray(0))
                                return
                            }
                            stream.buffer.write(packet.payload)
                            enqueueToHost(AdbWire.A_OKAY, remoteId, stream.localId, ByteArray(0))
                            if (!installWriteResponse.startsWith("Success")) {
                                openStreams.remove(remoteId)
                                enqueueToHost(
                                    AdbWire.A_WRTE,
                                    remoteId,
                                    stream.localId,
                                    installWriteResponse.toByteArray(Charsets.UTF_8),
                                )
                                enqueueToHost(AdbWire.A_CLSE, remoteId, stream.localId, ByteArray(0))
                            } else if (stream.buffer.size().toLong() >= stream.expectedBytes) {
                                openStreams.remove(remoteId)
                                receivedInstallSlices[stream.sliceName] = stream.buffer.toByteArray()
                                enqueueTimeoutPolls(emptyReadsBeforeInstallWriteReply)
                                enqueueToHost(
                                    AdbWire.A_WRTE,
                                    remoteId,
                                    stream.localId,
                                    installWriteResponse.toByteArray(Charsets.UTF_8),
                                )
                                enqueueToHost(AdbWire.A_CLSE, remoteId, stream.localId, ByteArray(0))
                            }
                        }
                        is FakeRemoteStream.SyncStream -> {
                            stream.rawIn.write(packet.payload)
                            enqueueToHost(AdbWire.A_OKAY, remoteId, stream.localId, ByteArray(0))
                            processSyncFrames(stream)
                        }
                    }
                }
                AdbWire.A_OKAY -> Unit
                AdbWire.A_CLSE -> {
                    openStreams.remove(packet.arg1)
                }
            }
        }

        private fun handleOpenService(localId: Int, remoteId: Int, service: String) {
            when {
                service.startsWith("shell:cmd package install-create -S ") -> {
                    if (floodZeroByteWritesOnCreate > 0) {
                        repeat(floodZeroByteWritesOnCreate) {
                            enqueueToHost(AdbWire.A_WRTE, remoteId, localId, ByteArray(0))
                        }
                    }
                    enqueueTimeoutPolls(emptyReadsBeforeInstallCreateReply)
                    enqueueToHost(
                        AdbWire.A_WRTE,
                        remoteId,
                        localId,
                        installCreateResponse.toByteArray(Charsets.UTF_8),
                    )
                    enqueueToHost(AdbWire.A_CLSE, remoteId, localId, ByteArray(0))
                }
                service.startsWith("exec:cmd package install-write -S ") -> {
                    val tokens = service.removePrefix("exec:").split(' ')
                    // cmd package install-write -S <bytes> <sessionId> <sliceName> -
                    val expected = tokens[4].toLong()
                    val sliceName = tokens[6]
                    openStreams[remoteId] = FakeRemoteStream.ExecInstallWrite(
                        remoteId = remoteId,
                        localId = localId,
                        expectedBytes = expected,
                        sliceName = sliceName,
                    )
                }
                service.startsWith("shell:cmd package install-commit ") -> {
                    val sessionId = service.substringAfterLast(' ')
                    committedSessions += sessionId
                    enqueueToHost(
                        AdbWire.A_WRTE,
                        remoteId,
                        localId,
                        installCommitResponse.toByteArray(Charsets.UTF_8),
                    )
                    enqueueToHost(AdbWire.A_CLSE, remoteId, localId, ByteArray(0))
                }
                service.startsWith("shell:cmd package install-abandon ") -> {
                    val sessionId = service.substringAfterLast(' ')
                    abandonedSessions += sessionId
                    enqueueToHost(
                        AdbWire.A_WRTE,
                        remoteId,
                        localId,
                        "Success\n".toByteArray(Charsets.UTF_8),
                    )
                    enqueueToHost(AdbWire.A_CLSE, remoteId, localId, ByteArray(0))
                }
                service == "sync:" -> {
                    openStreams[remoteId] = FakeRemoteStream.SyncStream(remoteId, localId)
                }
                else -> {
                    enqueueToHost(AdbWire.A_CLSE, remoteId, localId, ByteArray(0))
                }
            }
        }

        private fun processSyncFrames(stream: FakeRemoteStream.SyncStream) {
            val bytes = stream.rawIn.toByteArray()
            while (bytes.size - stream.consumedOffset >= 8) {
                val pos = stream.consumedOffset
                val id = String(bytes, pos, 4, Charsets.US_ASCII)
                val arg = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                when (id) {
                    "SEND" -> {
                        if (bytes.size - pos < 8 + arg) return
                        lastSyncSendSpec = String(bytes, pos + 8, arg, Charsets.UTF_8)
                        stream.consumedOffset = pos + 8 + arg
                    }
                    "DATA" -> {
                        if (bytes.size - pos < 8 + arg) return
                        maxObservedSyncDataChunk = maxOf(maxObservedSyncDataChunk, arg)
                        stream.fileBytes.write(bytes, pos + 8, arg)
                        stream.consumedOffset = pos + 8 + arg
                    }
                    "DONE" -> {
                        lastSyncDoneMtime = arg
                        stream.consumedOffset = pos + 8
                        receivedSyncFileBytes = stream.fileBytes.toByteArray()
                        enqueueTimeoutPolls(emptyReadsBeforeSyncDoneReply)
                        val fail = syncFailMessage
                        if (fail == null) {
                            val okay = ByteArray(8)
                            "OKAY".toByteArray(Charsets.US_ASCII).copyInto(okay, 0)
                            enqueueToHost(AdbWire.A_WRTE, stream.remoteId, stream.localId, okay)
                        } else {
                            val msgBytes = fail.toByteArray(Charsets.UTF_8)
                            val frame = ByteArray(8 + msgBytes.size)
                            "FAIL".toByteArray(Charsets.US_ASCII).copyInto(frame, 0)
                            ByteBuffer.wrap(frame, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(msgBytes.size)
                            msgBytes.copyInto(frame, 8)
                            enqueueToHost(AdbWire.A_WRTE, stream.remoteId, stream.localId, frame)
                        }
                    }
                    "QUIT" -> {
                        sawSyncQuit = true
                        stream.consumedOffset = pos + 8
                        openStreams.remove(stream.remoteId)
                        enqueueToHost(AdbWire.A_CLSE, stream.remoteId, stream.localId, ByteArray(0))
                        return
                    }
                    else -> throw AssertionError("Unexpected SYNC command $id")
                }
            }
        }

        private fun verifyTransferredPublicKeyAndFirstSignature(pubKeyPayload: ByteArray) {
            assertEquals(0.toByte(), pubKeyPayload.last())
            val base64Part = String(pubKeyPayload, 0, pubKeyPayload.size - 1, Charsets.US_ASCII)
                .substringBefore(' ')
            val struct = Base64.getDecoder().decode(base64Part)
            assertEquals(524, struct.size)
            val buf = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(64, buf.int)
            buf.int // n0inv
            val modLe = ByteArray(256).also(buf::get)
            val rrLe = ByteArray(256).also(buf::get)
            assertNotNull(rrLe)
            val exp = buf.int

            val modBe = ByteArray(257)
            for (i in 0 until 256) modBe[256 - i] = modLe[i]
            val n = BigInteger(modBe)
            val e = BigInteger.valueOf(exp.toLong() and 0xFFFFFFFFL)

            val sig = checkNotNull(capturedSignature)
            val m = BigInteger(1, sig).modPow(e, n).toByteArray()
            val padded = ByteArray(256)
            val start = if (m.size > 1 && m[0] == 0.toByte()) 1 else 0
            m.copyInto(padded, 256 - (m.size - start), start, m.size)
            assertArrayEquals(firstTokenSent, padded.copyOfRange(236, 256))
            verifiedSignatureWithTransferredPublicKey = true
        }

        private fun enqueueCnxn() {
            enqueueToHost(
                command = AdbWire.A_CNXN,
                arg0 = peerVersion.toInt(),
                arg1 = peerMaxData,
                payload = "device::ro.product.model=Pixel_Test;\u0000".toByteArray(Charsets.UTF_8),
            )
        }

        private fun enqueueToHost(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            val rawCheck = if (peerVersion < AdbWire.A_VERSION_SKIP_CHECKSUM) {
                AdbWire.payloadChecksum(payload)
            } else {
                0
            }
            val check = if (corruptChecksums) rawCheck xor 0xFF else rawCheck
            val headerBytes = AdbPacketHeader(
                command = command,
                arg0 = arg0,
                arg1 = arg1,
                dataLength = payload.size,
                dataCheck = check,
            ).encode()
            toHostBytes.addLast(headerBytes)
            if (payload.isNotEmpty()) {
                toHostBytes.addLast(payload.copyOf())
            }
        }

        private fun enqueueTimeoutPolls(count: Int) {
            repeat(count) {
                toHostBytes.addLast(ByteArray(0))
            }
        }
    }
}
