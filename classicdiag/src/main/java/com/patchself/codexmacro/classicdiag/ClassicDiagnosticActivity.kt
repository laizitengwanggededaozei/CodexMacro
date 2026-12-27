package com.patchself.codexmacro.classicdiag

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.patchself.codexmacro.bluetooth.HidUnicodeText
import com.patchself.codexmacro.protocol.CodexFrameDecoder
import com.patchself.codexmacro.protocol.CodexProtocol
import com.patchself.codexmacro.protocol.DecodeResult

/** Independent diagnostic; never installs a background service or changes the device name. */
class ClassicDiagnosticActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private var hid: BluetoothHidDevice? = null
    private var registered = false
    private var selected: BluetoothDevice? = null
    private var connected: BluetoothDevice? = null
    private var hosts = emptyList<BluetoothDevice>()
    private var owner = 0
    private var sending = false
    private var reportMode = true
    private var leds = 0
    private var ledWrites = 0
    private var vendorWrites = 0
    private var completeRpc = 0
    private var versionRequests = 0
    private var sentReports = 0
    private var failedReports = 0
    private val decoder = CodexFrameDecoder()
    private lateinit var status: TextView
    private lateinit var picker: Spinner
    private lateinit var ascii: Button
    private lateinit var unicode: Button
    private var message = "Press Register; then select the previously paired Windows PC and Connect."

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE || isFinishing || isDestroyed) return
            hid = proxy as BluetoothHidDevice
            refresh("Classic HID profile available. Press Register.")
        }
        override fun onServiceDisconnected(profile: Int) {
            stopSending()
            hid = null
            registered = false
            connected = null
            refresh("Classic HID profile disconnected.")
        }
    }

    private val callbacks = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registeredNow: Boolean) {
            registered = registeredNow
            if (!registeredNow) {
                stopSending()
                connected = null
                decoder.reset()
            }
            refresh(if (registeredNow) "Registered (system callback confirmed)." else "Not registered.")
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                if (connected != device) { stopSending(); decoder.reset(); ledWrites = 0; leds = 0; reportMode = true }
                connected = device
                refresh("Classic HID connected. Select this PC explicitly before testing.")
            } else if (connected == device) {
                stopSending()
                connected = null
                decoder.reset()
                refresh("Classic HID disconnected.")
            } else refresh("Classic HID connection state: $state.")
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            if (connected != device) return
            reportMode = protocol == BluetoothHidDevice.PROTOCOL_REPORT_MODE
            if (!reportMode) stopSending()
            refresh("Report protocol: " + if (reportMode) "report" else "boot (test disabled)")
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val proxy = hid ?: return
            val result = when {
                type == BluetoothHidDevice.REPORT_TYPE_INPUT && id.toInt() == CodexProtocol.keyboardReportId ->
                    ByteArray(CodexProtocol.keyboardReportSize)
                type == BluetoothHidDevice.REPORT_TYPE_INPUT && id.toInt() == CodexProtocol.reportId ->
                    ByteArray(CodexProtocol.reportBodySize)
                type == BluetoothHidDevice.REPORT_TYPE_INPUT && id.toInt() == HidUnicodeText.id ->
                    ByteArray(2)
                type == BluetoothHidDevice.REPORT_TYPE_OUTPUT && id.toInt() == CodexProtocol.keyboardReportId ->
                    byteArrayOf(leds.toByte())
                else -> null
            }
            if (result == null)
                proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
            else proxy.replyReport(device, type, id, result)
        }
        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            val valid = type == BluetoothHidDevice.REPORT_TYPE_OUTPUT && receive(device, id, data)
            hid?.reportError(device, if (valid) BluetoothHidDevice.ERROR_RSP_SUCCESS else BluetoothHidDevice.ERROR_RSP_INVALID_PARAM)
        }
        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray) {
            receive(device, reportId, data)
        }
        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            if (connected != device) return
            stopSending()
            connected = null
            decoder.reset()
            refresh("Classic HID cable unplugged.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
        }
        status = TextView(this).apply { textSize = 16f }
        layout.addView(status)
        picker = Spinner(this)
        layout.addView(picker)
        fun action(label: String, fn: () -> Unit): Button = Button(this).apply {
            text = label
            setOnClickListener { fn() }
            layout.addView(this)
        }
        action("Register Classic HID") { registerOrRequest() }
        action("Refresh paired devices") { refreshHosts() }
        action("Connect selected PC") { connectSelected() }
        ascii = action("ASCII: codexab") { sendAscii() }
        unicode = action("Unicode: 你好Codex") { sendUnicode() }
        action("Disconnect") {
            stopSending()
            connected?.let { hid?.disconnect(it) }
        }
        setContentView(layout)
        refresh(message)
        registerOrRequest()
    }

    private fun permissionsGranted(): Boolean = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun registerOrRequest() {
        if (!permissionsGranted()) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
            return
        }
        refreshHosts()
        val proxy = hid
        if (proxy == null) {
            if (adapter?.getProfileProxy(this, profileListener, BluetoothProfile.HID_DEVICE) != true)
                refresh("Classic HID profile unavailable.")
            return
        }
        if (registered) return
        val map = HidUnicodeText.map(CodexProtocol.reportMap)
        val sdp = BluetoothHidDeviceAppSdpSettings("CodexMacro Classic Diagnostic",
            "Independent Classic HID diagnostic", "CodexMacro", BluetoothHidDevice.SUBCLASS1_KEYBOARD, map)
        val accepted = proxy.registerApp(sdp, null, null, mainExecutor, callbacks)
        refresh(if (accepted) "Register request accepted; waiting for system callback." else "Register request rejected.")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && permissionsGranted()) registerOrRequest() else refresh("Bluetooth permission denied.")
    }

    private fun refreshHosts() {
        if (!permissionsGranted()) return
        hosts = adapter?.bondedDevices?.toList()?.sortedBy { it.name ?: "" } ?: emptyList()
        picker.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            hosts.map { it.name ?: "Paired device" })
    }
    private fun connectSelected() {
        if (!registered) { refresh("Register first."); return }
        val device = hosts.getOrNull(picker.selectedItemPosition) ?: run { refresh("Pair Windows first."); return }
        if (connected != null && connected != device) {
            refresh("Disconnect current host before selecting another.")
            return
        }
        selected = device
        if (connected == device) { refresh("Selected connected host. Focus a harmless Notepad field."); return }
        reportMode = true
        val accepted = hid?.connect(device) == true
        refresh(if (accepted) "Connect request accepted; waiting for system callback." else "Connect request rejected.")
    }

    private fun receive(device: BluetoothDevice, id: Byte, data: ByteArray): Boolean {
        if (connected != device) return false
        return when (id.toInt() and 255) {
            CodexProtocol.keyboardReportId -> if (data.size != 1) false else {
                leds = data[0].toInt() and 0x1f
                ledWrites++
                refresh(message)
                true
            }
            CodexProtocol.reportId -> if (data.size != CodexProtocol.reportBodySize) false else {
                vendorWrites++
                when (val result = decoder.consume(data)) {
                    is DecodeResult.Complete -> {
                        completeRpc++
                        if (result.json["method"]?.toString() == "\"sys.version\"") versionRequests++
                    }
                    else -> Unit
                }
                refresh(message)
                true
            }
            else -> false
        }
    }
    private fun ready() = registered && reportMode && !sending && connected != null && connected == selected
    private fun sendAscii() {
        val packets = buildList {
            for (c in "codexab") {
                add(CodexProtocol.keyboardReport(0, 4 + c.code - 'a'.code))
                add(ByteArray(CodexProtocol.keyboardReportSize))
            }
        }
        sendPackets(packets)
    }

    private fun sendUnicode() {
        // Do not change the host's Num Lock state in this diagnostic. Require actual LED evidence.
        if (ledWrites == 0 || leds and 1 == 0) {
            refresh("Unicode requires observed Num Lock ON. Toggle it on the Windows keyboard and retry.")
            return
        }
        val packets = HidUnicodeText.suffixPackets("你好Codex", initial = true, compact = false) ?: return
        sendPackets(packets)
    }
    private fun sendPackets(packets: List<ByteArray>) {
        if (!ready()) return
        val peer = selected ?: return
        val token = ++owner
        sending = true
        sentReports = 0
        failedReports = 0
        refresh("Sending fixed diagnostic text. No submit.")
        fun next(index: Int) {
            if (owner != token || !sending || connected != peer || !registered || !reportMode) return
            if (index == packets.size) {
                sending = false
                refresh("All reports accepted by Android. Check actual Windows text.")
                return
            }
            val packet = packets[index]
            if (hid?.sendReport(peer, CodexProtocol.keyboardReportId, packet) != true) {
                failedReports++
                hid?.sendReport(peer, CodexProtocol.keyboardReportId, ByteArray(CodexProtocol.keyboardReportSize))
                sending = false
                refresh("A report was rejected; no automatic retry.")
                return
            }
            sentReports++
            main.postDelayed({ next(index + 1) }, HidUnicodeText.delayAfter(packet))
        }
        next(0)
    }
    private fun stopSending() {
        if (sending) connected?.let { hid?.sendReport(it, CodexProtocol.keyboardReportId, ByteArray(CodexProtocol.keyboardReportSize)) }
        sending = false
        owner++
    }
    private fun refresh(note: String) {
        message = note
        if (!::status.isInitialized) return
        status.text = "Classic HID diagnostic (not production)\n$note\nRegistered: $registered · Connected: ${connected != null}\nLED output: $ledWrites · Num Lock: ${leds and 1 != 0}\nVendor ID6 writes: $vendorWrites · Complete RPC: $completeRpc · sys.version: $versionRequests\nLast test: accepted=$sentReports rejected=$failedReports"
        ascii.isEnabled = ready()
        unicode.isEnabled = ready()
    }

    override fun onStop() {
        stopSending()
        super.onStop()
    }

    override fun onDestroy() {
        stopSending()
        if (permissionsGranted()) {
            hid?.unregisterApp()
            hid?.let { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
        }
        hid = null
        super.onDestroy()
    }
}
