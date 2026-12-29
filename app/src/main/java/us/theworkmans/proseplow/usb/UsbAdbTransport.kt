package us.theworkmans.proseplow.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.withTimeoutOrNull
import us.theworkmans.proseplow.core.usb.AdbBulkChannel
import us.theworkmans.proseplow.core.usb.AdbCancelledException
import us.theworkmans.proseplow.core.usb.AdbDisconnectedException
import us.theworkmans.proseplow.core.usb.AdbUnauthorizedException
import us.theworkmans.proseplow.core.usb.ApkSlice
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Summary of a USB-connected Android device exposing the standard ADB USB interface (`0xFF / 0x42 /
 * 0x01`). Never reads or stores the hardware USB serial number.
 */
data class ConnectedAdbDevice(
    val id: String,
    val productLabel: String?,
)

/**
 * Platform seam between [UsbShareController] and Android's `UsbManager` / `ApplicationInfo`, so
 * device discovery, permission prompts, APK slicing and lock cutoffs run identically against fakes
 * in JVM unit tests.
 */
interface UsbHostPlatform {
    /** Lists currently attached USB devices that expose an ADB bulk IN/OUT interface. */
    fun listAdbDevices(): List<ConnectedAdbDevice>

    /** True when this app already holds USB device permission for [deviceId]. */
    fun hasPermission(deviceId: String): Boolean

    /** Prompts the user on this phone to grant USB device access for [deviceId]. */
    suspend fun requestPermission(deviceId: String): Boolean

    /** Claims the ADB USB interface on [deviceId] and returns an open [AdbBulkChannel]. */
    @Throws(IOException::class)
    fun openBulkChannel(deviceId: String): AdbBulkChannel

    /** Returns this phone's installed signed APK slices (`base.apk` plus any split APKs). */
    fun localApkSlices(): List<ApkSlice>

    object Unavailable : UsbHostPlatform {
        override fun listAdbDevices(): List<ConnectedAdbDevice> = emptyList()
        override fun hasPermission(deviceId: String): Boolean = false
        override suspend fun requestPermission(deviceId: String): Boolean = false
        override fun openBulkChannel(deviceId: String): AdbBulkChannel {
            throw AdbDisconnectedException("USB host support is unavailable")
        }
        override fun localApkSlices(): List<ApkSlice> = emptyList()
    }
}

/**
 * Production [UsbHostPlatform] backed by Android's [UsbManager] and `applicationInfo.sourceDir`
 * (`splitSourceDirs`). Uses zero sockets and zero extra manifest permissions.
 */
class AndroidUsbHostPlatform(context: Context) : UsbHostPlatform {

    private val app = context.applicationContext
    private val usbManager: UsbManager? = app.getSystemService(UsbManager::class.java)

    override fun listAdbDevices(): List<ConnectedAdbDevice> {
        val manager = usbManager ?: return emptyList()
        val devices = runCatching { manager.deviceList.values.toList() }.getOrDefault(emptyList())
        return devices
            .filter { findAdbInterface(it) != null }
            .sortedBy { it.deviceName }
            .map { device ->
                ConnectedAdbDevice(
                    id = device.deviceName,
                    productLabel = buildProductLabel(device),
                )
            }
    }

    override fun hasPermission(deviceId: String): Boolean {
        val manager = usbManager ?: return false
        val device = runCatching { manager.deviceList[deviceId] }.getOrNull() ?: return false
        return runCatching { manager.hasPermission(device) }.getOrDefault(false)
    }

    override suspend fun requestPermission(deviceId: String): Boolean {
        val manager = usbManager ?: return false
        val device = runCatching { manager.deviceList[deviceId] }.getOrNull() ?: return false
        if (runCatching { manager.hasPermission(device) }.getOrDefault(false)) {
            return true
        }
        val (waiterId, deferred) = UsbPermissionWaiters.register(deviceId)
        return try {
            val intent = Intent(app, UsbPermissionReceiver::class.java).apply {
                action = UsbPermissionReceiver.ACTION_USB_PERMISSION
                setPackage(app.packageName)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(app, 0, intent, flags)
            manager.requestPermission(device, pendingIntent)
            val callbackGranted = withTimeoutOrNull(PERMISSION_TIMEOUT_MILLIS) { deferred.await() } == true
            callbackGranted || hasPermission(deviceId)
        } finally {
            UsbPermissionWaiters.unregister(waiterId)
        }
    }

    @Throws(IOException::class)
    override fun openBulkChannel(deviceId: String): AdbBulkChannel {
        val manager = usbManager ?: throw AdbDisconnectedException("UsbManager unavailable")
        val device = runCatching { manager.deviceList[deviceId] }.getOrNull()
            ?: throw AdbDisconnectedException("USB device is no longer connected")
        if (!manager.hasPermission(device)) {
            throw AdbUnauthorizedException("USB access was not granted on this phone")
        }
        val resolved = findAdbInterface(device)
            ?: throw AdbDisconnectedException("Connected USB device does not expose an ADB interface")
        val connection = manager.openDevice(device)
            ?: throw AdbDisconnectedException("Could not open USB device connection")
        var claimed = false
        try {
            claimed = connection.claimInterface(resolved.usbInterface, true)
            if (!claimed) {
                throw AdbDisconnectedException("Could not claim ADB USB interface")
            }
            return AndroidUsbBulkChannel(
                usbManager = manager,
                deviceId = deviceId,
                connection = connection,
                usbInterface = resolved.usbInterface,
                inEndpoint = resolved.inEndpoint,
                outEndpoint = resolved.outEndpoint,
            )
        } catch (e: Throwable) {
            if (claimed) {
                runCatching { connection.releaseInterface(resolved.usbInterface) }
            }
            runCatching { connection.close() }
            throw e
        }
    }

    override fun localApkSlices(): List<ApkSlice> {
        val info = app.applicationInfo
        val paths = buildList {
            if (!info.sourceDir.isNullOrEmpty()) add(info.sourceDir)
            info.splitSourceDirs?.forEach { split ->
                if (!split.isNullOrEmpty()) add(split)
            }
        }
        return paths
            .map(::File)
            .filter { it.isFile && it.length() > 0L }
            .map { file -> ApkSlice(sizeBytes = file.length(), openStream = { FileInputStream(file) }) }
    }

    private data class ResolvedAdbEndpoints(
        val usbInterface: UsbInterface,
        val inEndpoint: UsbEndpoint,
        val outEndpoint: UsbEndpoint,
    )

    private fun findAdbInterface(device: UsbDevice): ResolvedAdbEndpoints? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass != ADB_INTERFACE_CLASS ||
                intf.interfaceSubclass != ADB_INTERFACE_SUBCLASS ||
                intf.interfaceProtocol != ADB_INTERFACE_PROTOCOL
            ) {
                continue
            }
            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) {
                    bulkIn = ep
                } else if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) {
                    bulkOut = ep
                }
            }
            if (bulkIn != null && bulkOut != null) {
                return ResolvedAdbEndpoints(intf, bulkIn, bulkOut)
            }
        }
        return null
    }

    private fun buildProductLabel(device: UsbDevice): String? {
        val manufacturer = runCatching { device.manufacturerName?.trim().orEmpty() }.getOrDefault("")
        val product = runCatching { device.productName?.trim().orEmpty() }.getOrDefault("")
        val combined = when {
            manufacturer.isEmpty() -> product
            product.isEmpty() -> manufacturer
            product.startsWith(manufacturer, ignoreCase = true) -> product
            else -> "$manufacturer $product"
        }.trim()
        return combined.ifEmpty { null }
    }

    companion object {
        const val ADB_INTERFACE_CLASS: Int = UsbConstants.USB_CLASS_VENDOR_SPEC
        const val ADB_INTERFACE_SUBCLASS: Int = 0x42
        const val ADB_INTERFACE_PROTOCOL: Int = 0x01
        private const val PERMISSION_TIMEOUT_MILLIS: Long = 60_000L
    }
}

/**
 * [AdbBulkChannel] over an open [UsbDeviceConnection], slicing large payloads to Linux's 16 KiB
 * `USBDEVFS_BULK` buffer limit, terminating exact packet-multiple bulk OUT transfers with a USB
 * zero-length packet so `adbd` FunctionFS URBs complete immediately, and releasing the USB
 * interface idempotently on close or lock.
 */
internal class AndroidUsbBulkChannel(
    private val isDevicePresent: () -> Boolean,
    private val outMaxPacketSize: Int,
    private val bulkOut: (buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int) -> Int,
    private val bulkIn: (buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int) -> Int,
    private val releaseResources: () -> Unit,
    private val elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime,
) : AdbBulkChannel {

    constructor(
        usbManager: UsbManager,
        deviceId: String,
        connection: UsbDeviceConnection,
        usbInterface: UsbInterface,
        inEndpoint: UsbEndpoint,
        outEndpoint: UsbEndpoint,
    ) : this(
        isDevicePresent = { runCatching { usbManager.deviceList.containsKey(deviceId) }.getOrDefault(false) },
        outMaxPacketSize = outEndpoint.maxPacketSize,
        bulkOut = { buf, off, len, timeout -> connection.bulkTransfer(outEndpoint, buf, off, len, timeout) },
        bulkIn = { buf, off, len, timeout -> connection.bulkTransfer(inEndpoint, buf, off, len, timeout) },
        releaseResources = {
            runCatching { connection.releaseInterface(usbInterface) }
            runCatching { connection.close() }
        },
    )

    private val closed = AtomicBoolean(false)
    private val zlpBuffer = ByteArray(0)

    private val inBuffer = ByteArray(MAX_USBFS_BULK_BYTES)
    private var inPos: Int = 0
    private var inLimit: Int = 0
    private var consecutiveFastFailures: Int = 0

    @Throws(IOException::class)
    override fun writeBlock(buffer: ByteArray, offset: Int, length: Int) {
        if (closed.get()) throw AdbCancelledException()
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length) {
            "Invalid USB write slice offset=$offset length=$length"
        }
        var pos = offset
        var remaining = length
        while (remaining > 0) {
            if (closed.get()) throw AdbCancelledException()
            val chunk = minOf(remaining, MAX_USBFS_BULK_BYTES)
            val sent = bulkOut(buffer, pos, chunk, WRITE_TIMEOUT_MILLIS)
            if (sent <= 0) {
                if (closed.get()) throw AdbCancelledException()
                throw AdbDisconnectedException("USB bulk write failed ($sent)")
            }
            pos += sent
            remaining -= sent
        }
        if (length > 0 && outMaxPacketSize >= MIN_ZLP_PACKET_SIZE && length % outMaxPacketSize == 0) {
            // Zero-length packet terminates the device's larger FunctionFS read URB.
            val zlp = bulkOut(zlpBuffer, 0, 0, WRITE_TIMEOUT_MILLIS)
            if (zlp < 0) {
                if (closed.get()) throw AdbCancelledException()
                throw AdbDisconnectedException("USB bulk ZLP write failed ($zlp)")
            }
        }
    }

    @Throws(IOException::class)
    override fun readSome(dest: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
        if (closed.get()) throw AdbCancelledException()
        if (length == 0) return 0

        if (inPos < inLimit) {
            val take = minOf(length, inLimit - inPos)
            inBuffer.copyInto(dest, offset, inPos, inPos + take)
            inPos += take
            return take
        }

        val boundedTimeout = timeoutMillis.coerceIn(1, MAX_SLICE_TIMEOUT_MILLIS)
        val deadline = elapsedRealtimeMillis() + boundedTimeout
        while (true) {
            if (closed.get()) throw AdbCancelledException()
            val left = (deadline - elapsedRealtimeMillis()).toInt()
            if (left <= 0) return 0

            val started = elapsedRealtimeMillis()
            val read = bulkIn(inBuffer, 0, inBuffer.size, left)
            val elapsed = elapsedRealtimeMillis() - started

            if (read > 0) {
                consecutiveFastFailures = 0
                val take = minOf(length, read)
                inBuffer.copyInto(dest, offset, 0, take)
                inPos = take
                inLimit = read
                return take
            }
            if (read == 0) {
                // Skip peer zero-length termination packet and keep reading within the slice.
                consecutiveFastFailures = 0
                continue
            }

            if (closed.get()) throw AdbCancelledException()
            if (!isDevicePresent()) {
                throw AdbDisconnectedException("USB device disconnected")
            }
            if (left >= FAST_FAIL_CHECK_MIN_TIMEOUT_MILLIS && elapsed < FAST_FAIL_THRESHOLD_MILLIS) {
                consecutiveFastFailures++
                if (consecutiveFastFailures >= MAX_CONSECUTIVE_FAST_FAILURES) {
                    throw AdbDisconnectedException("USB bulk IN endpoint closed")
                }
            } else {
                consecutiveFastFailures = 0
                return 0
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            inBuffer.fill(0)
            releaseResources()
        }
    }

    private companion object {
        /** Linux kernel `MAX_USBFS_BUFFER_SIZE` (`16 KiB`) for `USBDEVFS_BULK`. */
        const val MAX_USBFS_BULK_BYTES: Int = 16 * 1024
        const val MIN_ZLP_PACKET_SIZE: Int = 64
        const val WRITE_TIMEOUT_MILLIS: Int = 15_000
        const val MAX_SLICE_TIMEOUT_MILLIS: Int = 5_000
        const val FAST_FAIL_CHECK_MIN_TIMEOUT_MILLIS: Int = 200
        const val FAST_FAIL_THRESHOLD_MILLIS: Long = 40L
        const val MAX_CONSECUTIVE_FAST_FAILURES: Int = 4
    }
}
