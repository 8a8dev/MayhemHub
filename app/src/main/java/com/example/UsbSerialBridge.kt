package com.example

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** What kind of USB device is plugged in, as far as MayhemHub cares. */
enum class DeviceKind {
    /** PortaPack running Mayhem, exposing a CDC ACM serial port (1d50:6018). */
    PORTAPACK_SERIAL,

    /** Some other CDC ACM serial device. */
    GENERIC_SERIAL,

    /** HackRF in "HackRF mode" (1d50:6089): no serial port until it leaves that mode. */
    HACKRF_MODE,
}

data class DetectedDevice(val device: UsbDevice, val kind: DeviceKind) {
    val hasSerial: Boolean get() = kind != DeviceKind.HACKRF_MODE
    val vendorId: Int get() = device.vendorId
    val productId: Int get() = device.productId
}

/**
 * Native USB CDC ACM serial port for the PortaPack.
 *
 * Threading:
 *  - open/close/write run in order on one "usb-io" thread, so the UI thread and
 *    the WebView's JS thread never wait on a USB transfer.
 *  - Reads run on their own thread and hand bytes to [Listener.onData] as soon as
 *    each bulk transfer returns (no artificial batching delay).
 *  - All [Listener] callbacks arrive on background threads.
 */
class UsbSerialBridge(private val context: Context, private val listener: Listener) {

    interface Listener {
        /** [data] is reused for the next read: copy the first [length] bytes before returning. */
        fun onData(data: ByteArray, length: Int)
        fun onOpened(device: UsbDevice, baudRate: Int)
        /** The port closed. [lost] is true when it was not requested (unplug, I/O error). */
        fun onClosed(lost: Boolean)
        /** A device was unplugged or its permission changed. */
        fun onDevicesChanged()
        /** A USB device was plugged in. */
        fun onDeviceAttached()
        fun onPermissionResult(granted: Boolean)
    }

    companion object {
        private const val TAG = "UsbSerialBridge"
        private const val ACTION_USB_PERMISSION = "com.example.mayhemhub.USB_PERMISSION"

        const val VID_OPENMOKO = 0x1D50
        const val PID_PORTAPACK_SERIAL = 0x6018
        const val PID_HACKRF_ONE = 0x6089

        private const val USB_CLASS_CDC_DATA = 0x0A
        private const val USB_RT_ACM = 0x21
        private const val SET_LINE_CODING = 0x20
        private const val SET_CONTROL_LINE_STATE = 0x22
        private const val CONTROL_TIMEOUT_MS = 500

        // Android caps a single bulk transfer at 16 KiB on older releases.
        private const val MAX_TRANSFER = 16 * 1024
        private const val READ_TIMEOUT_MS = 100
        private const val WRITE_TIMEOUT_MS = 2000

        /** Builds the 7-byte CDC SET_LINE_CODING payload: 8N1 at [baudRate]. */
        fun lineCoding(baudRate: Int): ByteArray = byteArrayOf(
            (baudRate and 0xFF).toByte(),
            ((baudRate shr 8) and 0xFF).toByte(),
            ((baudRate shr 16) and 0xFF).toByte(),
            ((baudRate shr 24) and 0xFF).toByte(),
            0, // 1 stop bit
            0, // no parity
            8, // 8 data bits
        )
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val io: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "usb-io") }

    // Port state: written only on the io thread; read elsewhere.
    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var openDevice: UsbDevice? = null
    @Volatile private var endpointOut: UsbEndpoint? = null
    private var claimed: List<UsbInterface> = emptyList()
    private var currentBaud = 0
    private var controlInterfaceId = 0
    private var reader: ReadThread? = null

    private var permissionCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var registered = false

    val isOpen: Boolean get() = connection != null

    /** Runs [task] on the io thread; drops it (returning false) once [release] has been called. */
    private fun onIo(task: () -> Unit): Boolean = try {
        io.execute { task() }
        true
    } catch (e: java.util.concurrent.RejectedExecutionException) {
        false
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Log.d(TAG, "USB permission result: $granted")
                    val callbacks = synchronized(this@UsbSerialBridge) {
                        permissionCallbacks.also { permissionCallbacks = mutableListOf() }
                    }
                    callbacks.forEach { it(granted) }
                    listener.onPermissionResult(granted)
                    listener.onDevicesChanged()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> listener.onDeviceAttached()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val gone = intent.usbDevice()
                    val current = openDevice
                    if (current != null && (gone == null || gone.deviceName == current.deviceName)) {
                        onIo { closeOnIo(lost = true) }
                    }
                    listener.onDevicesChanged()
                }
            }
        }
    }

    /** Starts listening for permission and attach/detach broadcasts. */
    fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // The permission broadcast comes from our own PendingIntent and attach/detach
        // are protected system broadcasts, so the receiver need not be exported.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
    }

    /** Closes the port and stops all threads. The bridge cannot be reused afterwards. */
    fun release() {
        if (registered) {
            runCatching { context.unregisterReceiver(receiver) }
            registered = false
        }
        onIo { closeOnIo(lost = false) }
        io.shutdown()
    }

    // ------------------------------------------------------------------ discovery

    /** Finds the best candidate device: PortaPack serial, then any CDC serial, then HackRF mode. */
    fun findDevice(): DetectedDevice? {
        var generic: UsbDevice? = null
        var hackrf: UsbDevice? = null
        for (device in usbManager.deviceList.values) {
            if (device.vendorId == VID_OPENMOKO && device.productId == PID_PORTAPACK_SERIAL) {
                return DetectedDevice(device, DeviceKind.PORTAPACK_SERIAL)
            }
            if (device.vendorId == VID_OPENMOKO && device.productId == PID_HACKRF_ONE) {
                hackrf = device
            } else if (generic == null && findDataInterface(device) != null) {
                generic = device
            }
        }
        generic?.let { return DetectedDevice(it, DeviceKind.GENERIC_SERIAL) }
        hackrf?.let { return DetectedDevice(it, DeviceKind.HACKRF_MODE) }
        return null
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    /** JSON for the JS polyfill: {present, permitted, serial, vendorId, productId, open}. */
    fun deviceInfoJson(): String {
        val found = findDevice() ?: return """{"present":false}"""
        val permitted = runCatching { usbManager.hasPermission(found.device) }.getOrDefault(false)
        return """{"present":true,"permitted":$permitted,"serial":${found.hasSerial},""" +
            """"vendorId":${found.vendorId},"productId":${found.productId},"open":$isOpen}"""
    }

    /** Asks the user for USB permission (or answers immediately if already granted). */
    fun requestPermission(onResult: (Boolean) -> Unit) {
        val found = findDevice()
        if (found == null) {
            onResult(false)
            return
        }
        if (usbManager.hasPermission(found.device)) {
            onResult(true)
            return
        }
        val alreadyAsking = synchronized(this) {
            val asking = permissionCallbacks.isNotEmpty()
            permissionCallbacks.add(onResult)
            asking
        }
        if (alreadyAsking) return // one system dialog at a time; everyone gets the answer

        // FLAG_MUTABLE is required: the system adds EXTRA_DEVICE / EXTRA_PERMISSION_GRANTED.
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val pending = PendingIntent.getBroadcast(context, 0, intent, flags)
        try {
            usbManager.requestPermission(found.device, pending)
        } catch (e: Exception) {
            Log.e(TAG, "requestPermission failed", e)
            val callbacks = synchronized(this) {
                permissionCallbacks.also { permissionCallbacks = mutableListOf() }
            }
            callbacks.forEach { it(false) }
        }
    }

    // ------------------------------------------------------------------ open / close / write

    /** Opens the port off the main thread. [onResult] gets null on success or an error message. */
    fun open(baudRate: Int, onResult: (String?) -> Unit) {
        if (!onIo({ onResult(openOnIo(baudRate)) })) onResult("Bridge released")
    }

    fun close(onDone: () -> Unit = {}) {
        if (!onIo({ closeOnIo(lost = false); onDone() })) onDone()
    }

    /**
     * Queues [data] for transmission and returns immediately. Writes keep their order.
     * Returns false if the port is not open.
     */
    fun write(data: ByteArray): Boolean {
        if (connection == null) return false
        return onIo { writeOnIo(data) }
    }

    private fun openOnIo(baudRate: Int): String? {
        val found = findDevice() ?: return "No USB serial device connected"
        if (!found.hasSerial) return "Device is in HackRF mode, not serial mode"
        val device = found.device
        if (!usbManager.hasPermission(device)) return "USB permission not granted"

        // Already open on this device: just apply the requested baud rate. Avoids a
        // needless close/reopen when both the native UI and the page ask to connect.
        val existing = connection
        if (existing != null && openDevice?.deviceName == device.deviceName) {
            if (baudRate != currentBaud) {
                setLineCoding(existing, baudRate)
                currentBaud = baudRate
            }
            return null
        }
        closeOnIo(lost = false)

        val data = findDataInterface(device) ?: return "No CDC data interface found"
        val control = findControlInterface(device)
        val conn = usbManager.openDevice(device) ?: return "Could not open USB device"

        val toClaim = listOfNotNull(control, data.intf)
        val claimedNow = mutableListOf<UsbInterface>()
        for (intf in toClaim) {
            if (conn.claimInterface(intf, true)) {
                claimedNow += intf
            } else if (intf === data.intf) {
                claimedNow.forEach { conn.releaseInterface(it) }
                conn.close()
                return "Could not claim USB interface"
            } else {
                Log.w(TAG, "Could not claim control interface ${intf.id}; continuing")
            }
        }

        controlInterfaceId = control?.id ?: data.intf.id
        setLineCoding(conn, baudRate)
        // DTR + RTS: tells the firmware a terminal is attached.
        conn.controlTransfer(USB_RT_ACM, SET_CONTROL_LINE_STATE, 0x03, controlInterfaceId, null, 0, CONTROL_TIMEOUT_MS)

        claimed = claimedNow
        endpointOut = data.out
        openDevice = device
        currentBaud = baudRate
        connection = conn
        reader = ReadThread(conn, data.inp).also { it.start() }

        Log.i(TAG, "Opened ${device.deviceName} at $baudRate baud")
        listener.onOpened(device, baudRate)
        return null
    }

    private fun setLineCoding(conn: UsbDeviceConnection, baudRate: Int) {
        val coding = lineCoding(baudRate)
        val r = conn.controlTransfer(USB_RT_ACM, SET_LINE_CODING, 0, controlInterfaceId, coding, coding.size, CONTROL_TIMEOUT_MS)
        if (r < 0) Log.w(TAG, "SET_LINE_CODING failed ($r); device may ignore it")
    }

    private fun closeOnIo(lost: Boolean) {
        val conn = connection ?: return
        connection = null
        endpointOut = null
        // Stop the reader before closing the connection it is blocked on.
        reader?.let {
            it.running = false
            if (Thread.currentThread() !== it) it.join(READ_TIMEOUT_MS * 3L)
        }
        reader = null
        claimed.forEach { runCatching { conn.releaseInterface(it) } }
        claimed = emptyList()
        runCatching { conn.close() }
        openDevice = null
        currentBaud = 0
        Log.i(TAG, "Port closed (lost=$lost)")
        listener.onClosed(lost)
    }

    private fun writeOnIo(data: ByteArray) {
        val conn = connection ?: return
        val ep = endpointOut ?: return
        var offset = 0
        while (offset < data.size) {
            val len = minOf(MAX_TRANSFER, data.size - offset)
            val n = conn.bulkTransfer(ep, data, offset, len, WRITE_TIMEOUT_MS)
            if (n <= 0) {
                Log.e(TAG, "USB write failed ($n) after $offset/${data.size} bytes")
                return
            }
            offset += n
        }
    }

    private inner class ReadThread(
        private val conn: UsbDeviceConnection,
        private val ep: UsbEndpoint,
    ) : Thread("usb-read") {
        @Volatile var running = true

        override fun run() {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val buffer = ByteArray(MAX_TRANSFER)
            var fastFailures = 0
            while (running) {
                val started = SystemClock.uptimeMillis()
                val n = try {
                    conn.bulkTransfer(ep, buffer, buffer.size, READ_TIMEOUT_MS)
                } catch (e: Exception) {
                    -1
                }
                if (!running) break
                if (n > 0) {
                    fastFailures = 0
                    listener.onData(buffer, n)
                } else if (n < 0 && SystemClock.uptimeMillis() - started < READ_TIMEOUT_MS / 2) {
                    // -1 well before the timeout means an I/O error, not "no data yet".
                    if (++fastFailures >= 20) {
                        Log.e(TAG, "USB read keeps failing; treating device as lost")
                        onIo { if (connection === conn) closeOnIo(lost = true) }
                        break
                    }
                    SystemClock.sleep(5)
                } else {
                    fastFailures = 0 // plain timeout: nothing to read, loop straight back
                }
            }
        }
    }

    // ------------------------------------------------------------------ descriptor helpers

    private class DataInterface(val intf: UsbInterface, val inp: UsbEndpoint, val out: UsbEndpoint)

    /**
     * Finds the CDC data interface (class 0x0A) with bulk IN+OUT endpoints.
     * Deliberately strict: "any interface with bulk endpoints" also matches flash
     * drives and powered-hub peripherals, which we must never claim.
     */
    private fun findDataInterface(device: UsbDevice): DataInterface? {
        var anyBulk: DataInterface? = null
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            var inp: UsbEndpoint? = null
            var out: UsbEndpoint? = null
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) inp = ep else out = ep
            }
            if (inp == null || out == null) continue
            if (intf.interfaceClass == USB_CLASS_CDC_DATA) return DataInterface(intf, inp, out)
            if (anyBulk == null) anyBulk = DataInterface(intf, inp, out)
        }
        // For a known PortaPack, trust any bulk pair even if the class code is unexpected.
        val isPortaPack = device.vendorId == VID_OPENMOKO && device.productId == PID_PORTAPACK_SERIAL
        return if (isPortaPack) anyBulk else null
    }

    private fun findControlInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_COMM) return intf
        }
        return null
    }

    private fun Intent.usbDevice(): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
}
