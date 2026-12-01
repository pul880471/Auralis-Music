package dev.pul.hiresplayer

import android.app.Application
import dev.pul.hiresplayer.audio.NativeAudioBridge
import dev.pul.hiresplayer.config.PersistentConfigStore
import dev.pul.hiresplayer.scanner.FlacLibraryScanner
import dev.pul.hiresplayer.usb.UsbDacManager

class HiResPlayerApp : Application() {
    lateinit var nativeBridge: NativeAudioBridge
        private set
    lateinit var configStore: PersistentConfigStore
        private set
    lateinit var libraryScanner: FlacLibraryScanner
        private set
    lateinit var usbDacManager: UsbDacManager
        private set

    override fun onCreate() {
        super.onCreate()
        nativeBridge = NativeAudioBridge()
        nativeBridge.initEngine(65536)
        configStore = PersistentConfigStore(this)
        libraryScanner = FlacLibraryScanner(this, nativeBridge)
        usbDacManager = UsbDacManager(this, nativeBridge)
    }

    override fun onTerminate() {
        usbDacManager.stopMonitoring()
        nativeBridge.destroyEngine()
        super.onTerminate()
    }
}
