package dev.pul.hiresplayer.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import dev.pul.hiresplayer.audio.NativeAudioBridge
import dev.pul.hiresplayer.model.DacKind
import dev.pul.hiresplayer.model.TargetDacPreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * USB OTG Device Manager for Direct UAC1/UAC2 Audio Bypass.
 * - Detects UAC Audio devices (specifically KT02H20 and FiiO JA11 / JCally JM12 0x2972:0x0102/0x0101)
 * - Requests UsbManager permission automatically
 * - Opens UsbDeviceConnection and passes raw fileDescriptor (FD) + rawDescriptors to C++17 UsbDirectEngine
 * - Handles clean hot-plug attach/detach transitions without dropping playback state!
 */
class UsbDacManager(
    private val context: Context,
    private val nativeBridge: NativeAudioBridge
) {
    companion object {
        const val ACTION_USB_PERMISSION = "dev.pul.hiresplayer.USB_PERMISSION"
        const val VID_FIIO = 0x2972
        const val PID_JA11_UAC2 = 0x0102
        const val PID_JA11_UAC1 = 0x0101
        const val VID_KT_MICRO = 0x31B2
        const val VID_KT_MICRO_ALT = 0x22E8
    }

    data class ConnectedUsbDac(
        val deviceName: String,
        val productName: String,
        val vendorId: Int,
        val productId: Int,
        val dacKind: DacKind,
        val rawFd: Int
    )

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var activeConnection: UsbDeviceConnection? = null
    private var activeDevice: UsbDevice? = null
    private var targetPref: TargetDacPreference = TargetDacPreference.AUTO_ALL_UAC
    private var receiverRegistered = false

    private val _connectedDac = MutableStateFlow<ConnectedUsbDac?>(null)
    val connectedDac: StateFlow<ConnectedUsbDac?> = _connectedDac.asStateFlow()

    var onDacStateChanged: (() -> Unit)? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }

            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null && isUsbAudioDac(device)) {
                        requestOrOpenDevice(device)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null && activeDevice?.deviceName == device.deviceName) {
                        detachActiveDac()
                    }
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null && isUsbAudioDac(device)) {
                        openAndAttachToNative(device)
                    }
                }
            }
        }
    }

    fun startMonitoring(preference: TargetDacPreference = TargetDacPreference.AUTO_ALL_UAC) {
        targetPref = preference
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_USB_PERMISSION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(usbReceiver, filter)
            }
            receiverRegistered = true
        }
        scanConnectedDevices()
    }

    fun updateTargetPreference(preference: TargetDacPreference) {
        targetPref = preference
        scanConnectedDevices()
    }

    fun stopMonitoring() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
        detachActiveDac()
    }

    fun scanConnectedDevices() {
        val candidates = usbManager.deviceList.values.filter { isUsbAudioDac(it) }
        if (candidates.isEmpty()) {
            if (activeDevice != null) detachActiveDac()
            return
        }
        val preferred = candidates.maxByOrNull { scoreDevice(it) } ?: return
        if (activeDevice?.deviceName == preferred.deviceName && activeConnection != null) {
            return
        }
        requestOrOpenDevice(preferred)
    }

    fun handleAttachIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
        if (device != null && isUsbAudioDac(device)) {
            requestOrOpenDevice(device)
        }
    }

    private fun requestOrOpenDevice(device: UsbDevice) {
        if (usbManager.hasPermission(device)) {
            openAndAttachToNative(device)
        } else {
            val permIntent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pi = PendingIntent.getBroadcast(context, device.deviceId, permIntent, flags)
            usbManager.requestPermission(device, pi)
        }
    }

    private fun openAndAttachToNative(device: UsbDevice) {
        detachActiveDac()
        val conn = usbManager.openDevice(device) ?: return
        val rawDesc = conn.rawDescriptors ?: ByteArray(0)
        val fd = conn.fileDescriptor
        val product = device.productName ?: "USB Audio DAC"
        val attached = nativeBridge.attachUsbDac(
            usbFd = fd,
            rawDescriptors = rawDesc,
            vid = device.vendorId,
            pid = device.productId,
            productName = product
        )
        if (attached) {
            activeConnection = conn
            activeDevice = device
            _connectedDac.value = ConnectedUsbDac(
                deviceName = device.deviceName,
                productName = product,
                vendorId = device.vendorId,
                productId = device.productId,
                dacKind = classifyDevice(device),
                rawFd = fd
            )
            onDacStateChanged?.invoke()
        } else {
            conn.close()
        }
    }

    fun detachActiveDac() {
        nativeBridge.detachUsbDac()
        activeConnection?.close()
        activeConnection = null
        activeDevice = null
        _connectedDac.value = null
        onDacStateChanged?.invoke()
    }

    private fun classifyDevice(device: UsbDevice): DacKind {
        if (device.vendorId == VID_FIIO && (device.productId == PID_JA11_UAC2 || device.productId == PID_JA11_UAC1)) {
            return DacKind.FIIO_JA11
        }
        val prod = (device.productName ?: "").uppercase()
        if (prod.contains("JA11") || prod.contains("JM12")) return DacKind.FIIO_JA11
        if (device.vendorId == VID_KT_MICRO || device.vendorId == VID_KT_MICRO_ALT ||
            prod.contains("KT02H20") || prod.contains("KT_USB")
        ) {
            return DacKind.KT02H20
        }
        return DacKind.GENERIC_UAC
    }

    private fun scoreDevice(device: UsbDevice): Int {
        val kind = classifyDevice(device)
        return when (targetPref) {
            TargetDacPreference.PREFER_KT02H20 -> if (kind == DacKind.KT02H20) 200 else 50
            TargetDacPreference.PREFER_FIIO_JA11 -> if (kind == DacKind.FIIO_JA11) 200 else 50
            TargetDacPreference.AUTO_ALL_UAC -> when (kind) {
                DacKind.FIIO_JA11 -> 150
                DacKind.KT02H20 -> 140
                else -> 80
            }
        }
    }

    private fun isUsbAudioDac(device: UsbDevice): Boolean {
        if (device.vendorId == VID_FIIO && (device.productId == PID_JA11_UAC2 || device.productId == PID_JA11_UAC1)) {
            return true
        }
        if (device.vendorId == VID_KT_MICRO || device.vendorId == VID_KT_MICRO_ALT) {
            return true
        }
        // Accept ALL USB Audio Class (UAC1 / UAC2) DACs regardless of manufacturer/chipset
        // (CX31993, ALC5686/4050, CS43131, ES9281, Savitech, Apple Dongle, generic UAC1/2)!
        if (device.deviceClass == UsbConstants.USB_CLASS_AUDIO) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                return true
            }
        }
        return false
    }
}
