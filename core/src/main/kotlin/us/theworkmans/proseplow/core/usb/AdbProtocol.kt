package us.theworkmans.proseplow.core.usb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Base exception for all ADB USB wire-protocol, transport, authentication and timeout failures. */
open class AdbException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Thrown when an untrusted USB peer violates ADB packet framing, bounds, checksums or state. */
class AdbProtocolException(message: String, cause: Throwable? = null) : AdbException(message, cause)

/** Thrown when the USB cable disconnects or the peer closes its USB bulk endpoints. */
class AdbDisconnectedException(
    message: String = "USB connection lost",
    cause: Throwable? = null,
) : AdbException(message, cause)

/** Thrown when the recipient phone denies or fails to authorise USB debugging. */
class AdbUnauthorizedException(
    message: String = "USB debugging was not authorised on the other phone",
    cause: Throwable? = null,
) : AdbException(message, cause)

/** Thrown when an ADB packet or user prompt exceeds its bounded wait deadline. */
class AdbReadTimeoutException(
    message: String = "Timed out waiting for the other phone",
    cause: Throwable? = null,
) : AdbException(message, cause)

/** Thrown when a transfer is cancelled by the user or aborted immediately by an app lock. */
class AdbCancelledException(
    message: String = "USB transfer cancelled",
    cause: Throwable? = null,
) : AdbException(message, cause)

/**
 * Thrown when the peer closes an active ADB stream while the host is writing to it, preserving any
 * bounded diagnostic text ([remoteOutput]) already received on that stream.
 */
class AdbStreamClosedException(
    val remoteOutput: String,
    message: String = "ADB stream closed by peer",
) : AdbException(message)

/**
 * Low-level USB bulk packet seam used by [AdbConnection].
 *
 * Over USB, ADB frames each message with a payload as **two** distinct USB bulk writes: first the
 * 24-byte little-endian [AdbPacketHeader], and second (when `dataLength > 0`) the `dataLength`
 * payload bytes. Implementing the seam at [writeBlock] / [readSome] keeps `:core` free of Android
 * dependencies while allowing JVM unit tests to verify the exact 24-byte header + payload split.
 */
interface AdbBulkChannel : Closeable {
    /**
     * Transmits [length] bytes starting at [offset] in [buffer] as one logical ADB wire block over
     * the USB bulk OUT endpoint.
     */
    @Throws(IOException::class)
    fun writeBlock(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset)

    /**
     * Reads between `1` and [length] bytes into [dest] starting at [offset] from the USB bulk IN
     * endpoint, waiting up to [timeoutMillis].
     *
     * @return the number of bytes read (`1..length`), or `0` if [timeoutMillis] elapsed before any
     *   byte arrived. Throws [AdbDisconnectedException] or [IOException] if the USB link closed.
     */
    @Throws(IOException::class)
    fun readSome(
        dest: ByteArray,
        offset: Int = 0,
        length: Int = dest.size - offset,
        timeoutMillis: Int,
    ): Int
}

/**
 * 24-byte little-endian ADB transport packet header (`struct amessage`).
 *
 * Every incoming header is validated for `magic == command.inv()` and `dataLength in
 * 0..MAX_ACCEPTED_PAYLOAD` before any payload buffer is allocated, preventing an untrusted USB
 * peer from triggering out-of-memory allocations.
 */
data class AdbPacketHeader(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val dataLength: Int,
    val dataCheck: Int,
    val magic: Int = command.inv(),
) {
    /** Serialises this header into its 24-byte little-endian wire representation. */
    fun encode(): ByteArray {
        val out = ByteArray(AdbWire.HEADER_BYTES)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(command)
            putInt(arg0)
            putInt(arg1)
            putInt(dataLength)
            putInt(dataCheck)
            putInt(magic)
        }
        return out
    }

    companion object {
        /** Decodes and validates a 24-byte little-endian ADB packet header. */
        @Throws(AdbProtocolException::class)
        fun decodeAndValidate(bytes: ByteArray): AdbPacketHeader {
            if (bytes.size != AdbWire.HEADER_BYTES) {
                throw AdbProtocolException("ADB header must be ${AdbWire.HEADER_BYTES} bytes, got ${bytes.size}")
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val command = buf.int
            val arg0 = buf.int
            val arg1 = buf.int
            val dataLength = buf.int
            val dataCheck = buf.int
            val magic = buf.int
            if (magic != command.inv()) {
                throw AdbProtocolException(
                    "Invalid ADB header magic 0x${magic.toUInt().toString(16)} for command 0x${command.toUInt().toString(16)}",
                )
            }
            if (dataLength < 0 || dataLength > AdbWire.MAX_ACCEPTED_PAYLOAD) {
                throw AdbProtocolException("Rejected ADB payload length $dataLength outside 0..${AdbWire.MAX_ACCEPTED_PAYLOAD}")
            }
            return AdbPacketHeader(command, arg0, arg1, dataLength, dataCheck, magic)
        }
    }
}

/** One decoded ADB transport packet: its validated 24-byte [header] and optional [payload]. */
class AdbPacket(
    val header: AdbPacketHeader,
    val payload: ByteArray = AdbWire.EMPTY_BYTES,
) {
    val command: Int get() = header.command
    val arg0: Int get() = header.arg0
    val arg1: Int get() = header.arg1
}

/** ADB wire-protocol constants and checksum calculation. */
object AdbWire {
    const val HEADER_BYTES: Int = 24

    const val A_SYNC: Int = 0x434e5953
    const val A_CNXN: Int = 0x4e584e43
    const val A_OPEN: Int = 0x4e45504f
    const val A_OKAY: Int = 0x59414b4f
    const val A_CLSE: Int = 0x45534c43
    const val A_WRTE: Int = 0x45545257
    const val A_AUTH: Int = 0x48545541

    const val A_VERSION_MIN: UInt = 0x01000000u
    const val A_VERSION_SKIP_CHECKSUM: UInt = 0x01000001u

    const val ADB_AUTH_TOKEN: Int = 1
    const val ADB_AUTH_SIGNATURE: Int = 2
    const val ADB_AUTH_RSAPUBLICKEY: Int = 3

    /** Maximum outgoing payload advertised in `A_CNXN` (256 KiB). */
    const val HOST_MAX_DATA: Int = 256 * 1024

    /** Legacy minimum `maxdata` floor supported by older `adbd` builds (4 KiB). */
    const val MIN_PEER_MAX_DATA: Int = 4 * 1024

    /** Hard defensive cap on incoming `data_length` from an untrusted USB peer (1 MiB). */
    const val MAX_ACCEPTED_PAYLOAD: Int = 1024 * 1024

    /** Maximum control packets tolerated during handshake or stream waits before aborting. */
    const val MAX_CONTROL_PACKETS: Int = 64

    /** Maximum text/control bytes buffered on a single shell, exec or sync stream response. */
    const val MAX_STREAM_RESPONSE_BYTES: Int = 64 * 1024

    const val DEFAULT_PACKET_TIMEOUT_MILLIS: Long = 15_000L
    const val DEFAULT_AUTH_TIMEOUT_MILLIS: Long = 120_000L
    const val DEFAULT_POLL_SLICE_MILLIS: Int = 500

    internal val EMPTY_BYTES: ByteArray = ByteArray(0)
    internal val HOST_BANNER: ByteArray = "host::features=cmd\u0000".toByteArray(Charsets.UTF_8)

    /** Sum of unsigned payload bytes modulo `2^32`, used when `peerVersion < 0x01000001`. */
    fun payloadChecksum(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var sum = 0
        for (i in offset until offset + length) {
            sum += data[i].toInt() and 0xFF
        }
        return sum
    }
}

/**
 * Host-side ADB connection over an [AdbBulkChannel].
 *
 * Performs the `A_CNXN` / `A_AUTH` handshake with an ephemeral [AdbRsaKey], negotiates `maxdata`
 * and checksum skipping, and multiplexes one active [AdbStream] at a time with strict `A_OKAY`
 * flow control and defensive untrusted-peer bounds.
 */
class AdbConnection(
    private val channel: AdbBulkChannel,
    private val packetTimeoutMillis: Long = AdbWire.DEFAULT_PACKET_TIMEOUT_MILLIS,
    private val authTimeoutMillis: Long = AdbWire.DEFAULT_AUTH_TIMEOUT_MILLIS,
    private val pollSliceMillis: Int = AdbWire.DEFAULT_POLL_SLICE_MILLIS,
) : Closeable {

    private var connected: Boolean = false
    private var skipChecksum: Boolean = false
    private var nextLocalStreamId: Int = 1

    /** Negotiated maximum payload size for outgoing `A_WRTE` packets (`4,096..262,144` bytes). */
    var negotiatedMaxData: Int = AdbWire.MIN_PEER_MAX_DATA
        private set

    /** Peer protocol version reported in `A_CNXN`. */
    var peerVersion: UInt = AdbWire.A_VERSION_MIN
        private set

    /** Peer banner string reported in `A_CNXN` (trimmed of trailing NULs). */
    var peerBanner: String = ""
        private set

    /**
     * Performs the ADB host `A_CNXN` handshake and ephemeral RSA-2048 authentication.
     *
     * @param rsaKey ephemeral in-memory RSA-2048 keypair for this session.
     * @param onAwaitingAuthorization invoked when the recipient phone displays its
     *   *"Allow USB debugging?"* prompt after receiving `ADB_AUTH_RSAPUBLICKEY`.
     * @param checkCancelled invoked before and during every read wait; throws
     *   [AdbCancelledException] when the user cancels or the app locks.
     */
    @Throws(IOException::class)
    fun connect(
        rsaKey: AdbRsaKey,
        onAwaitingAuthorization: () -> Unit = {},
        checkCancelled: () -> Unit = {},
    ) {
        check(!connected) { "AdbConnection is already connected" }
        checkCancelled()

        sendPacket(
            command = AdbWire.A_CNXN,
            arg0 = AdbWire.A_VERSION_SKIP_CHECKSUM.toInt(),
            arg1 = AdbWire.HOST_MAX_DATA,
            payload = AdbWire.HOST_BANNER,
            alwaysComputeChecksum = true,
        )

        var authTokensSeen = 0
        var awaitingUserApproval = false
        var packetsSeen = 0

        while (packetsSeen < AdbWire.MAX_CONTROL_PACKETS) {
            packetsSeen++
            val waitMillis = if (awaitingUserApproval) authTimeoutMillis else packetTimeoutMillis
            val packet = try {
                readPacket(
                    timeoutMillis = waitMillis,
                    verifyChecksum = false,
                    checkCancelled = checkCancelled,
                )
            } catch (e: AdbReadTimeoutException) {
                if (awaitingUserApproval) {
                    throw AdbUnauthorizedException(
                        "Timed out waiting for USB debugging authorisation on the other phone",
                        e,
                    )
                }
                throw e
            }

            when (packet.command) {
                AdbWire.A_CNXN -> {
                    val version = packet.arg0.toUInt()
                    if (version < AdbWire.A_VERSION_MIN) {
                        throw AdbProtocolException(
                            "Unsupported peer ADB version 0x${version.toString(16)}",
                        )
                    }
                    if (version < AdbWire.A_VERSION_SKIP_CHECKSUM) {
                        val expected = AdbWire.payloadChecksum(packet.payload)
                        if (packet.header.dataCheck != expected) {
                            throw AdbProtocolException("ADB CNXN payload checksum mismatch")
                        }
                    }
                    peerVersion = version
                    skipChecksum = version >= AdbWire.A_VERSION_SKIP_CHECKSUM
                    val rawPeerMax = packet.arg1.toUInt()
                    negotiatedMaxData = when {
                        rawPeerMax < AdbWire.MIN_PEER_MAX_DATA.toUInt() -> AdbWire.MIN_PEER_MAX_DATA
                        rawPeerMax > AdbWire.HOST_MAX_DATA.toUInt() -> AdbWire.HOST_MAX_DATA
                        else -> rawPeerMax.toInt()
                    }
                    peerBanner = packet.payload
                        .toString(Charsets.UTF_8)
                        .trimEnd('\u0000')
                        .take(256)
                    connected = true
                    return
                }
                AdbWire.A_AUTH -> {
                    if (packet.arg0 != AdbWire.ADB_AUTH_TOKEN) {
                        throw AdbProtocolException("Unexpected A_AUTH type ${packet.arg0} from peer")
                    }
                    if (packet.payload.size != AdbRsaKey.ADB_TOKEN_BYTES) {
                        throw AdbProtocolException(
                            "Invalid ADB_AUTH_TOKEN length ${packet.payload.size}",
                        )
                    }
                    authTokensSeen++
                    when (authTokensSeen) {
                        1 -> {
                            val sig = rsaKey.signToken(packet.payload)
                            sendPacket(
                                command = AdbWire.A_AUTH,
                                arg0 = AdbWire.ADB_AUTH_SIGNATURE,
                                arg1 = 0,
                                payload = sig,
                                alwaysComputeChecksum = true,
                            )
                        }
                        2 -> {
                            val pubKeyPayload = rsaKey.publicKeyPayload()
                            sendPacket(
                                command = AdbWire.A_AUTH,
                                arg0 = AdbWire.ADB_AUTH_RSAPUBLICKEY,
                                arg1 = 0,
                                payload = pubKeyPayload,
                                alwaysComputeChecksum = true,
                            )
                            awaitingUserApproval = true
                            onAwaitingAuthorization()
                        }
                        else -> {
                            throw AdbUnauthorizedException(
                                "USB debugging authorisation was rejected or looped by peer",
                            )
                        }
                    }
                }
                AdbWire.A_CLSE -> {
                    // Ignore stale A_CLSE packets left in the peer's USB FIFO from an earlier connection.
                }
                else -> {
                    throw AdbProtocolException(
                        "Unexpected ADB packet 0x${packet.command.toUInt().toString(16)} during handshake",
                    )
                }
            }
        }
        throw AdbProtocolException("Exceeded maximum ADB handshake packet count")
    }

    /**
     * Opens a new ADB stream to [destination] (for example `"shell:cmd package ..."` or `"sync:"`).
     * The trailing NUL terminator required by the ADB wire specification is appended automatically
     * if not already present.
     */
    @Throws(IOException::class)
    fun openStream(
        destination: String,
        timeoutMillis: Long = packetTimeoutMillis,
        checkCancelled: () -> Unit = {},
    ): AdbStream {
        check(connected) { "AdbConnection is not connected" }
        require(destination.isNotEmpty()) { "ADB stream destination must not be empty" }
        checkCancelled()

        val localId = nextLocalStreamId++
        if (nextLocalStreamId <= 0) nextLocalStreamId = 1

        val nulTerminated = if (destination.endsWith('\u0000')) destination else "$destination\u0000"
        val destBytes = nulTerminated.toByteArray(Charsets.UTF_8)
        if (destBytes.size > negotiatedMaxData) {
            throw AdbProtocolException("ADB OPEN destination exceeds negotiated maxdata")
        }
        sendPacket(
            command = AdbWire.A_OPEN,
            arg0 = localId,
            arg1 = 0,
            payload = destBytes,
        )

        var controlSeen = 0
        while (controlSeen < AdbWire.MAX_CONTROL_PACKETS) {
            controlSeen++
            val packet = readPacket(
                timeoutMillis = timeoutMillis,
                verifyChecksum = !skipChecksum,
                checkCancelled = checkCancelled,
            )
            when (packet.command) {
                AdbWire.A_OKAY -> {
                    if (packet.arg1 == localId) {
                        val remoteId = packet.arg0
                        if (remoteId == 0) {
                            throw AdbProtocolException("Peer returned invalid remote stream id 0")
                        }
                        return AdbStream(this, localId, remoteId)
                    }
                }
                AdbWire.A_CLSE -> {
                    if (packet.arg1 == localId) {
                        if (packet.arg0 != 0) {
                            sendCloseQuietly(localId, packet.arg0)
                        }
                        throw AdbStreamClosedException(
                            remoteOutput = "",
                            message = "Peer rejected ADB stream open",
                        )
                    }
                }
                AdbWire.A_WRTE -> {
                    if (packet.arg1 != localId && packet.arg0 != 0 && packet.arg1 != 0) {
                        sendCloseQuietly(packet.arg1, packet.arg0)
                    } else {
                        throw AdbProtocolException("Received A_WRTE before A_OKAY on stream $localId")
                    }
                }
                else -> {
                    throw AdbProtocolException(
                        "Unexpected ADB packet 0x${packet.command.toUInt().toString(16)} awaiting A_OKAY",
                    )
                }
            }
        }
        throw AdbProtocolException("Exceeded control packet limit opening ADB stream")
    }

    /**
     * Opens `"shell:<command>"`, reads its complete UTF-8 response until `A_CLSE`, and returns the
     * output.
     */
    @Throws(IOException::class)
    fun runShellCommand(
        command: String,
        timeoutMillis: Long = packetTimeoutMillis,
        checkCancelled: () -> Unit = {},
    ): String {
        openStream("shell:$command", timeoutMillis = packetTimeoutMillis, checkCancelled = checkCancelled).use { stream ->
            return stream.readAllTextUntilClose(timeoutMillis = timeoutMillis, checkCancelled = checkCancelled)
        }
    }

    override fun close() {
        channel.close()
    }

    internal fun sendStreamWrite(
        localId: Int,
        remoteId: Int,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(length in 1..negotiatedMaxData) {
            "A_WRTE length $length outside 1..$negotiatedMaxData"
        }
        sendPacket(
            command = AdbWire.A_WRTE,
            arg0 = localId,
            arg1 = remoteId,
            payload = buffer,
            payloadOffset = offset,
            payloadLength = length,
        )
    }

    internal fun sendStreamOkay(localId: Int, remoteId: Int) {
        sendPacket(
            command = AdbWire.A_OKAY,
            arg0 = localId,
            arg1 = remoteId,
            payload = AdbWire.EMPTY_BYTES,
        )
    }

    internal fun sendCloseQuietly(localId: Int, remoteId: Int) {
        try {
            sendPacket(
                command = AdbWire.A_CLSE,
                arg0 = localId,
                arg1 = remoteId,
                payload = AdbWire.EMPTY_BYTES,
            )
        } catch (_: IOException) {
            // Transport is already closing or disconnected.
        }
    }

    internal fun readStreamPacket(
        timeoutMillis: Long,
        checkCancelled: () -> Unit,
    ): AdbPacket = readPacket(
        timeoutMillis = timeoutMillis,
        verifyChecksum = !skipChecksum,
        checkCancelled = checkCancelled,
    )

    internal fun defaultPacketTimeoutMillis(): Long = packetTimeoutMillis

    @Throws(IOException::class)
    private fun sendPacket(
        command: Int,
        arg0: Int,
        arg1: Int,
        payload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size - payloadOffset,
        alwaysComputeChecksum: Boolean = false,
    ) {
        val checksum = if (payloadLength == 0 || (skipChecksum && !alwaysComputeChecksum)) {
            0
        } else {
            AdbWire.payloadChecksum(payload, payloadOffset, payloadLength)
        }
        val header = AdbPacketHeader(
            command = command,
            arg0 = arg0,
            arg1 = arg1,
            dataLength = payloadLength,
            dataCheck = checksum,
        )
        val headerBytes = header.encode()
        channel.writeBlock(headerBytes, 0, AdbWire.HEADER_BYTES)
        if (payloadLength > 0) {
            channel.writeBlock(payload, payloadOffset, payloadLength)
        }
    }

    @Throws(IOException::class)
    private fun readPacket(
        timeoutMillis: Long,
        verifyChecksum: Boolean,
        checkCancelled: () -> Unit,
    ): AdbPacket {
        val headerBytes = ByteArray(AdbWire.HEADER_BYTES)
        readExactWithTimeout(
            dest = headerBytes,
            length = AdbWire.HEADER_BYTES,
            totalTimeoutMillis = timeoutMillis,
            checkCancelled = checkCancelled,
        )
        val header = AdbPacketHeader.decodeAndValidate(headerBytes)
        val payload = if (header.dataLength == 0) {
            AdbWire.EMPTY_BYTES
        } else {
            ByteArray(header.dataLength).also { buf ->
                readExactWithTimeout(
                    dest = buf,
                    length = header.dataLength,
                    totalTimeoutMillis = packetTimeoutMillis,
                    checkCancelled = checkCancelled,
                )
            }
        }
        if (verifyChecksum && header.dataLength > 0) {
            val actual = AdbWire.payloadChecksum(payload)
            if (header.dataCheck != actual) {
                throw AdbProtocolException(
                    "ADB payload checksum mismatch: expected 0x${header.dataCheck.toUInt().toString(16)}, got 0x${actual.toUInt().toString(16)}",
                )
            }
        }
        return AdbPacket(header, payload)
    }

    @Throws(IOException::class)
    private fun readExactWithTimeout(
        dest: ByteArray,
        length: Int,
        totalTimeoutMillis: Long,
        checkCancelled: () -> Unit,
    ) {
        var offset = 0
        var remainingMillis = totalTimeoutMillis.coerceAtLeast(1L)
        while (offset < length) {
            checkCancelled()
            val sliceMillis = minOf(remainingMillis, pollSliceMillis.toLong()).coerceAtLeast(1L).toInt()
            val n = channel.readSome(dest, offset, length - offset, sliceMillis)
            if (n > 0) {
                offset += n
            } else if (n == 0) {
                remainingMillis -= sliceMillis
                if (remainingMillis <= 0L) {
                    throw AdbReadTimeoutException()
                }
            } else {
                throw AdbDisconnectedException("USB endpoint read returned $n")
            }
        }
    }
}

/**
 * One open bidirectional ADB stream (`localId` <-> `remoteId`).
 *
 * Enforces ADB stream flow control: every outgoing `A_WRTE` waits for its `A_OKAY` acknowledgement
 * before the next `A_WRTE` is sent, while safely buffering and acknowledging any interleaved
 * incoming `A_WRTE` diagnostic output (capped at [AdbWire.MAX_STREAM_RESPONSE_BYTES]) so full-duplex
 * `exec:` and `sync:` streams can never deadlock or drop mid-stream failure messages.
 */
class AdbStream internal constructor(
    private val connection: AdbConnection,
    val localId: Int,
    val remoteId: Int,
) : Closeable {

    private val incomingBuffer = ByteArrayOutputStream()
    private var incomingReadOffset: Int = 0
    private var incomingSnapshots = ByteArray(0)
    private var closedByPeer: Boolean = false
    private var closedLocally: Boolean = false

    /**
     * Streams [length] bytes from [buffer] starting at [offset] in chunks of at most
     * [AdbConnection.negotiatedMaxData], awaiting `A_OKAY` after each packet.
     */
    @Throws(IOException::class)
    fun writeAll(
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
        timeoutMillis: Long = connection.defaultPacketTimeoutMillis(),
        checkCancelled: () -> Unit = {},
    ) {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length) {
            "Invalid buffer slice offset=$offset length=$length size=${buffer.size}"
        }
        var pos = offset
        var rem = length
        while (rem > 0) {
            checkCancelled()
            if (closedByPeer || closedLocally) {
                throw AdbStreamClosedException(bufferedText())
            }
            val take = minOf(rem, connection.negotiatedMaxData)
            connection.sendStreamWrite(localId, remoteId, buffer, pos, take)
            awaitWriteOkay(timeoutMillis, checkCancelled)
            pos += take
            rem -= take
        }
    }

    /**
     * Reads exact [length] bytes from incoming `A_WRTE` packets on this stream (used by `sync:`
     * `OKAY` / `FAIL` status frames).
     */
    @Throws(IOException::class)
    fun readExactBytes(
        length: Int,
        timeoutMillis: Long = connection.defaultPacketTimeoutMillis(),
        checkCancelled: () -> Unit = {},
    ): ByteArray {
        require(length in 0..AdbWire.MAX_STREAM_RESPONSE_BYTES) {
            "Requested stream read length $length out of bounds"
        }
        if (length == 0) return AdbWire.EMPTY_BYTES
        val out = ByteArray(length)
        var pos = 0
        while (pos < length) {
            val available = availableBufferedBytes()
            if (available > 0) {
                val take = minOf(length - pos, available)
                incomingSnapshots.copyInto(
                    destination = out,
                    destinationOffset = pos,
                    startIndex = incomingReadOffset,
                    endIndex = incomingReadOffset + take,
                )
                incomingReadOffset += take
                pos += take
            } else {
                if (closedByPeer) {
                    throw AdbStreamClosedException(
                        remoteOutput = bufferedText(),
                        message = "ADB stream closed before $length bytes were received",
                    )
                }
                pumpOneIncomingPacket(timeoutMillis, checkCancelled)
            }
        }
        return out
    }

    /** Reads all remaining UTF-8 output on this stream until the peer sends `A_CLSE`. */
    @Throws(IOException::class)
    fun readAllTextUntilClose(
        timeoutMillis: Long = connection.defaultPacketTimeoutMillis(),
        checkCancelled: () -> Unit = {},
    ): String {
        while (!closedByPeer) {
            pumpOneIncomingPacket(timeoutMillis, checkCancelled)
        }
        return bufferedText()
    }

    override fun close() {
        if (!closedLocally) {
            closedLocally = true
            connection.sendCloseQuietly(localId, remoteId)
        }
    }

    private fun availableBufferedBytes(): Int {
        if (incomingSnapshots.size != incomingBuffer.size()) {
            incomingSnapshots = incomingBuffer.toByteArray()
        }
        return incomingSnapshots.size - incomingReadOffset
    }

    private fun bufferedText(): String =
        incomingBuffer.toByteArray().toString(Charsets.UTF_8)

    private fun appendIncoming(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (incomingBuffer.size() + bytes.size > AdbWire.MAX_STREAM_RESPONSE_BYTES) {
            throw AdbProtocolException("ADB stream response exceeded ${AdbWire.MAX_STREAM_RESPONSE_BYTES} bytes")
        }
        incomingBuffer.write(bytes)
    }

    @Throws(IOException::class)
    private fun awaitWriteOkay(timeoutMillis: Long, checkCancelled: () -> Unit) {
        var controlSeen = 0
        while (controlSeen < AdbWire.MAX_CONTROL_PACKETS) {
            controlSeen++
            val packet = connection.readStreamPacket(timeoutMillis, checkCancelled)
            when (packet.command) {
                AdbWire.A_OKAY -> {
                    if (packet.arg0 == remoteId && packet.arg1 == localId) {
                        return
                    }
                }
                AdbWire.A_WRTE -> {
                    if (packet.arg0 == remoteId && packet.arg1 == localId) {
                        appendIncoming(packet.payload)
                        connection.sendStreamOkay(localId, remoteId)
                    } else if (packet.arg0 != 0 && packet.arg1 != 0) {
                        connection.sendCloseQuietly(packet.arg1, packet.arg0)
                    }
                }
                AdbWire.A_CLSE -> {
                    if (packet.arg1 == localId) {
                        closedByPeer = true
                        if (!closedLocally) {
                            closedLocally = true
                            connection.sendCloseQuietly(localId, remoteId)
                        }
                        throw AdbStreamClosedException(bufferedText())
                    }
                }
                else -> {
                    throw AdbProtocolException(
                        "Unexpected ADB packet 0x${packet.command.toUInt().toString(16)} awaiting write A_OKAY",
                    )
                }
            }
        }
        throw AdbProtocolException("Exceeded control packet limit awaiting write A_OKAY")
    }

    @Throws(IOException::class)
    private fun pumpOneIncomingPacket(timeoutMillis: Long, checkCancelled: () -> Unit) {
        var straySeen = 0
        while (straySeen < AdbWire.MAX_CONTROL_PACKETS) {
            val packet = connection.readStreamPacket(timeoutMillis, checkCancelled)
            when (packet.command) {
                AdbWire.A_WRTE -> {
                    if (packet.arg0 == remoteId && packet.arg1 == localId) {
                        connection.sendStreamOkay(localId, remoteId)
                        if (packet.payload.isEmpty()) {
                            straySeen++
                        } else {
                            appendIncoming(packet.payload)
                            return
                        }
                    } else if (packet.arg0 != 0 && packet.arg1 != 0) {
                        straySeen++
                        connection.sendCloseQuietly(packet.arg1, packet.arg0)
                    } else {
                        straySeen++
                    }
                }
                AdbWire.A_CLSE -> {
                    if (packet.arg1 == localId) {
                        closedByPeer = true
                        if (!closedLocally) {
                            closedLocally = true
                            connection.sendCloseQuietly(localId, remoteId)
                        }
                        return
                    }
                    straySeen++
                }
                AdbWire.A_OKAY -> {
                    straySeen++
                }
                else -> {
                    throw AdbProtocolException(
                        "Unexpected ADB packet 0x${packet.command.toUInt().toString(16)} reading stream",
                    )
                }
            }
        }
        throw AdbProtocolException("Exceeded stray packet limit reading ADB stream")
    }
}
