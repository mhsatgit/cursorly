package com.cursorly.trackpad.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import com.cursorly.trackpad.discovery.HostDiscoveryManager
import com.cursorly.trackpad.input.HidReportAction
import com.cursorly.trackpad.input.LocalHidGestureEngine
import com.cursorly.trackpad.model.ConnectionState
import com.cursorly.trackpad.model.ConnectionStatus
import com.cursorly.trackpad.model.ConnectionTarget
import com.cursorly.trackpad.model.HostStateSync
import com.cursorly.trackpad.model.TrackpadOrientation
import com.cursorly.trackpad.protocol.PacketCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Standalone Bluetooth HID Mouse/Trackpad transport using Android's BluetoothHidDevice API.
 * Allows controlling any Windows/macOS/Linux PC natively over Bluetooth with no PC host app running.
 */
class BluetoothHidTransport(private val context: Context) : TrackpadTransport {

    companion object {
        private const val REPORT_ID_MOUSE = 1
        private const val CONNECT_TIMEOUT_SEC = 12L

        // Standard Mouse HID Descriptor (Report ID 1):
        // Byte 0: 3 buttons + 5 padding bits
        // Byte 1: X (-127..127)
        // Byte 2: Y (-127..127)
        // Byte 3: Vertical Wheel (-127..127)
        // Byte 4: Horizontal AC Pan (-127..127)
        private val MOUSE_HID_DESCRIPTOR = byteArrayOf(
            0x05, 0x01,       // Usage Page (Generic Desktop)
            0x09, 0x02,       // Usage (Mouse)
            0xA1.toByte(), 0x01, // Collection (Application)
            0x85.toByte(), REPORT_ID_MOUSE.toByte(), // Report ID (1)
            0x09, 0x01,       // Usage (Pointer)
            0xA1.toByte(), 0x00, // Collection (Physical)
            0x05, 0x09,       // Usage Page (Button)
            0x19, 0x01,       // Usage Minimum (Button 1)
            0x29, 0x03,       // Usage Maximum (Button 3)
            0x15, 0x00,       // Logical Minimum (0)
            0x25, 0x01,       // Logical Maximum (1)
            0x95.toByte(), 0x03, // Report Count (3)
            0x75, 0x01,       // Report Size (1)
            0x81.toByte(), 0x02, // Input (Data, Var, Abs)
            0x95.toByte(), 0x01, // Report Count (1)
            0x75, 0x05,       // Report Size (5)
            0x81.toByte(), 0x03, // Input (Const, Var, Abs)
            0x05, 0x01,       // Usage Page (Generic Desktop)
            0x09, 0x30,       // Usage (X)
            0x09, 0x31,       // Usage (Y)
            0x09, 0x38,       // Usage (Wheel)
            0x15, 0x81.toByte(), // Logical Minimum (-127)
            0x25, 0x7F,       // Logical Maximum (127)
            0x75, 0x08,       // Report Size (8)
            0x95.toByte(), 0x03, // Report Count (3)
            0x81.toByte(), 0x06, // Input (Data, Var, Rel)
            0x05, 0x0C,       // Usage Page (Consumer)
            0x0A, 0x38, 0x02, // Usage (AC Pan - Horizontal Wheel)
            0x15, 0x81.toByte(), // Logical Minimum (-127)
            0x25, 0x7F,       // Logical Maximum (127)
            0x75, 0x08,       // Report Size (8)
            0x95.toByte(), 0x01, // Report Count (1)
            0x81.toByte(), 0x06, // Input (Data, Var, Rel)
            0xC0.toByte(),    // End Collection (Physical)
            0xC0.toByte(),    // End Collection (Application)
        )
    }

    private val gestureEngine = LocalHidGestureEngine()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var pendingFuture: ScheduledFuture<*>? = null
    private var connectTimeoutFuture: ScheduledFuture<*>? = null
    private var registerRetryFuture: ScheduledFuture<*>? = null
    private val attemptSeq = AtomicInteger(0)

    private val _status = MutableStateFlow(ConnectionStatus())
    override val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _rttMs = MutableStateFlow<Int?>(null)
    override val rttMs: StateFlow<Int?> = _rttMs.asStateFlow()

    private val _remoteState = MutableStateFlow<HostStateSync?>(null)
    override val remoteState: StateFlow<HostStateSync?> = _remoteState.asStateFlow()

    @Volatile
    private var adapter: BluetoothAdapter? = null
    @Volatile
    private var hidDevice: BluetoothHidDevice? = null
    @Volatile
    private var hostDevice: BluetoothDevice? = null
    @Volatile
    private var pendingTarget: ConnectionTarget? = null
    @Volatile
    private var appRegistered = false
    @Volatile
    private var protocolMode: Byte = BluetoothHidDevice.PROTOCOL_REPORT_MODE
    @Volatile
    private var manualDisconnect = false

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        @SuppressLint("MissingPermission")
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            appRegistered = registered
            val target = pendingTarget ?: return
            val hid = hidDevice ?: return
            if (registered) {
                val mac = target.btAddress
                val device = if (!mac.isNullOrBlank()) adapter?.getRemoteDevice(mac) else pluggedDevice
                if (device == null) {
                    connectTimeoutFuture?.cancel(false)
                    _status.value = ConnectionStatus(ConnectionState.ERROR, target, "Target Bluetooth PC not found")
                    return
                }
                initiateHidConnect(hid, device, target)
            } else if (_status.value.state == ConnectionState.CONNECTING && !manualDisconnect) {
                connectTimeoutFuture?.cancel(false)
                _status.value = ConnectionStatus(
                    ConnectionState.ERROR,
                    target,
                    "HID registration failed — try 'BT Host' or toggle Bluetooth",
                )
            }
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            val target = pendingTarget
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectTimeoutFuture?.cancel(false)
                    hostDevice = device
                    protocolMode = BluetoothHidDevice.PROTOCOL_REPORT_MODE
                    val deviceName = if (HostDiscoveryManager.hasBluetoothPermissions(context)) {
                        try {
                            device?.name
                        } catch (_: SecurityException) {
                            null
                        }
                    } else {
                        null
                    }
                    _status.value = ConnectionStatus(
                        state = ConnectionState.CONNECTED,
                        target = target,
                        detail = "${target?.hostName ?: deviceName ?: "PC"} · BT HID Mouse",
                    )
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    _status.value = ConnectionStatus(
                        state = ConnectionState.CONNECTING,
                        target = target,
                        detail = "Connecting BT HID to ${target?.hostName ?: "PC"}...",
                    )
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasConnecting = _status.value.state == ConnectionState.CONNECTING
                    val wasConnected = _status.value.state == ConnectionState.CONNECTED
                    connectTimeoutFuture?.cancel(false)
                    hostDevice = null
                    pendingFuture?.cancel(false)
                    pendingFuture = null
                    gestureEngine.reset()
                    if (!manualDisconnect && wasConnecting && target != null) {
                        _status.value = ConnectionStatus(
                            state = ConnectionState.ERROR,
                            target = target,
                            detail = "PC rejected BT HID — re-pair PC while Cursorly is open, or use 'BT Host'",
                        )
                    } else if (wasConnected || manualDisconnect) {
                        _status.value = ConnectionStatus(ConnectionState.DISCONNECTED, null, "Not connected")
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            val hid = hidDevice ?: return
            val dev = device ?: return
            if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                val empty = if (protocolMode == BluetoothHidDevice.PROTOCOL_BOOT_MODE) {
                    byteArrayOf(0, 0, 0, 0)
                } else {
                    byteArrayOf(0, 0, 0, 0, 0)
                }
                try {
                    hid.replyReport(dev, type, id, empty)
                } catch (_: Exception) {
                }
            } else {
                try {
                    hid.reportError(dev, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                } catch (_: Exception) {
                }
            }
        }

        override fun onSetProtocol(device: BluetoothDevice?, protocol: Byte) {
            protocolMode = protocol
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            // Accepted
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice?) {
            connectTimeoutFuture?.cancel(false)
            hostDevice = null
            pendingFuture?.cancel(false)
            pendingFuture = null
            gestureEngine.reset()
            _status.value = ConnectionStatus(ConnectionState.DISCONNECTED, null, "Not connected")
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        @SuppressLint("MissingPermission")
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val hid = proxy as BluetoothHidDevice
            hidDevice = hid
            val target = pendingTarget ?: return
            val attemptId = attemptSeq.get()
            registerHidApp(hid, target, attemptId, allowRetry = true)
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                appRegistered = false
                hidDevice = null
                hostDevice = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerHidApp(
        hid: BluetoothHidDevice,
        target: ConnectionTarget,
        attemptId: Int,
        allowRetry: Boolean,
    ) {
        if (manualDisconnect || attemptSeq.get() != attemptId) return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Cursorly Trackpad",
            "Precision Wireless Trackpad",
            "Cursorly",
            BluetoothHidDevice.SUBCLASS1_MOUSE,
            MOUSE_HID_DESCRIPTOR,
        )
        val ok = try {
            hid.registerApp(sdp, null, null, executor, hidCallback)
        } catch (_: Exception) {
            false
        }
        if (!ok) {
            if (allowRetry) {
                registerRetryFuture?.cancel(false)
                registerRetryFuture = executor.schedule(
                    { registerHidApp(hid, target, attemptId, allowRetry = false) },
                    350,
                    TimeUnit.MILLISECONDS,
                )
            } else if (!manualDisconnect && attemptSeq.get() == attemptId) {
                connectTimeoutFuture?.cancel(false)
                _status.value = ConnectionStatus(
                    ConnectionState.ERROR,
                    target,
                    "HID registration failed — try 'BT Host' or toggle Bluetooth",
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun initiateHidConnect(hid: BluetoothHidDevice, device: BluetoothDevice, target: ConnectionTarget) {
        try {
            if (hid.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED) {
                connectTimeoutFuture?.cancel(false)
                hostDevice = device
                protocolMode = BluetoothHidDevice.PROTOCOL_REPORT_MODE
                _status.value = ConnectionStatus(
                    state = ConnectionState.CONNECTED,
                    target = target,
                    detail = "${target.hostName} · BT HID Mouse",
                )
                return
            }
        } catch (_: Exception) {
        }

        val initiated = try {
            hid.connect(device)
        } catch (_: Exception) {
            false
        }
        if (!initiated) {
            connectTimeoutFuture?.cancel(false)
            _status.value = ConnectionStatus(
                state = ConnectionState.ERROR,
                target = target,
                detail = "PC rejected BT HID — re-pair PC while Cursorly is open, or use 'BT Host'",
            )
        }
    }

    @SuppressLint("MissingPermission")
    override fun connect(target: ConnectionTarget) {
        if (!HostDiscoveryManager.hasBluetoothPermissions(context)) {
            _status.value = ConnectionStatus(ConnectionState.ERROR, target, "Bluetooth permission required")
            return
        }
        val btMgr = context.getSystemService(BluetoothManager::class.java)
        val btAdapter = btMgr?.adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            _status.value = ConnectionStatus(ConnectionState.ERROR, target, "Enable Bluetooth first")
            return
        }
        if (target.btAddress.isNullOrBlank()) {
            _status.value = ConnectionStatus(ConnectionState.ERROR, target, "Bluetooth MAC address unavailable")
            return
        }

        disconnect()
        manualDisconnect = false
        val attemptId = attemptSeq.incrementAndGet()
        adapter = btAdapter
        pendingTarget = target
        executor.execute { gestureEngine.reset() }
        _status.value = ConnectionStatus(
            state = ConnectionState.CONNECTING,
            target = target,
            detail = "Starting Bluetooth HID Mouse...",
        )

        connectTimeoutFuture?.cancel(false)
        connectTimeoutFuture = executor.schedule(
            {
                if (!manualDisconnect && attemptSeq.get() == attemptId && _status.value.state == ConnectionState.CONNECTING) {
                    _status.value = ConnectionStatus(
                        state = ConnectionState.ERROR,
                        target = target,
                        detail = "BT HID timed out — re-pair PC while Cursorly is open, or use 'BT Host'",
                    )
                }
            },
            CONNECT_TIMEOUT_SEC,
            TimeUnit.SECONDS,
        )

        val proxyOpened = btAdapter.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
        if (!proxyOpened) {
            connectTimeoutFuture?.cancel(false)
            _status.value = ConnectionStatus(
                state = ConnectionState.ERROR,
                target = target,
                detail = "Bluetooth HID Mouse unsupported on this device — use 'BT Host'",
            )
        }
    }

    @SuppressLint("MissingPermission")
    override fun disconnect() {
        manualDisconnect = true
        attemptSeq.incrementAndGet()
        connectTimeoutFuture?.cancel(false)
        connectTimeoutFuture = null
        registerRetryFuture?.cancel(false)
        registerRetryFuture = null
        val device = hostDevice
        val hid = hidDevice
        if (device != null && hid != null) {
            try {
                hid.disconnect(device)
            } catch (_: Exception) {
            }
        }
        if (hid != null) {
            try {
                hid.unregisterApp()
            } catch (_: Exception) {
            }
            try {
                adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
            } catch (_: Exception) {
            }
        }
        appRegistered = false
        hidDevice = null
        hostDevice = null
        pendingTarget = null
        executor.execute {
            pendingFuture?.cancel(false)
            pendingFuture = null
            gestureEngine.reset()
        }
        _status.value = ConnectionStatus(ConnectionState.DISCONNECTED, null, "Not connected")
    }

    private fun schedulePendingCheck() {
        pendingFuture?.cancel(false)
        pendingFuture = null
        val delayMs = gestureEngine.nextPendingDelayMs() ?: return
        pendingFuture = executor.schedule(
            {
                val actions = gestureEngine.pollPendingActions()
                for (act in actions) {
                    sendHidReport(act)
                }
                schedulePendingCheck()
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    override fun sendTouch(eventType: Int, pointerId: Int, x: Float, y: Float, timestampSec: Double) {
        executor.execute {
            val actions = when (eventType) {
                PacketCodec.EVENT_DOWN -> gestureEngine.onTouchDown(pointerId, x, y, timestampSec)
                PacketCodec.EVENT_MOVE -> gestureEngine.onTouchMove(pointerId, x, y, timestampSec)
                PacketCodec.EVENT_UP -> gestureEngine.onTouchUp(pointerId, x, y, timestampSec)
                else -> emptyList()
            }
            for (act in actions) {
                sendHidReport(act)
            }
            schedulePendingCheck()
        }
    }

    override fun sendExplicitButton(maskBit: Int, pressed: Boolean) {
        executor.execute {
            sendHidReport(gestureEngine.setExplicitButton(maskBit, pressed))
        }
    }

    override fun sendControl(jsonPayload: String) {
        executor.execute {
            try {
                val obj = JSONObject(jsonPayload)
                when (obj.optString("action")) {
                    "set_sensitivity" -> gestureEngine.sensitivity = obj.optDouble("value", 0.5).toFloat()
                    "toggle_precision" -> gestureEngine.precisionMode = !gestureEngine.precisionMode
                    "set_orientation" -> {
                        gestureEngine.orientation = if (obj.optString("orientation").startsWith("landscape")) {
                            TrackpadOrientation.LANDSCAPE
                        } else {
                            TrackpadOrientation.PORTRAIT
                        }
                    }
                    "toggle_orientation" -> {
                        gestureEngine.orientation = if (gestureEngine.orientation == TrackpadOrientation.PORTRAIT) {
                            TrackpadOrientation.LANDSCAPE
                        } else {
                            TrackpadOrientation.PORTRAIT
                        }
                    }
                    "set_natural_scroll" -> gestureEngine.naturalScroll = obj.optBoolean("enabled", false)
                    "set_tap_to_click" -> gestureEngine.tapToClick = obj.optBoolean("enabled", true)
                    "left_click" -> gestureEngine.clickButton(0x01).forEach { sendHidReport(it) }
                    "right_click" -> gestureEngine.clickButton(0x02).forEach { sendHidReport(it) }
                    "middle_click" -> gestureEngine.clickButton(0x04).forEach { sendHidReport(it) }
                }
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendHidReport(action: HidReportAction) {
        val hid = hidDevice ?: return
        val device = hostDevice ?: return
        val report = if (protocolMode == BluetoothHidDevice.PROTOCOL_BOOT_MODE) {
            byteArrayOf(
                (action.buttons and 0x07).toByte(),
                action.dx.coerceIn(-127, 127).toByte(),
                action.dy.coerceIn(-127, 127).toByte(),
                action.wheelV.coerceIn(-127, 127).toByte(),
            )
        } else {
            byteArrayOf(
                (action.buttons and 0x07).toByte(),
                action.dx.coerceIn(-127, 127).toByte(),
                action.dy.coerceIn(-127, 127).toByte(),
                action.wheelV.coerceIn(-127, 127).toByte(),
                action.wheelH.coerceIn(-127, 127).toByte(),
            )
        }
        val reportId = if (protocolMode == BluetoothHidDevice.PROTOCOL_BOOT_MODE) 0 else REPORT_ID_MOUSE
        try {
            hid.sendReport(device, reportId, report)
        } catch (_: Exception) {
        }
    }
}
