package hu.parkradar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class ConnStatus { IDLE, BT_OFF, SCANNING, CONNECTING, CONNECTED }

data class RadarState(
    val status: ConnStatus = ConnStatus.IDLE,
    /** Távolság mm-ben; null = nincs érvényes mérés (nincs akadály a hatótávban). */
    val distanceMm: Int? = null,
    /** Igaz, ha az akadály a szenzor holtterébe került (közvetlenül előtte még közel volt). */
    val tooClose: Boolean = false
)

/**
 * A kapcsolat a firmware-rel:
 *  - Service  6e400001-...  (ESP32 hirdeti)
 *  - Distance 6e400002-...  (Notify, uint16 little endian, mm; 0xFFFF = érvénytelen)
 */
@SuppressLint("MissingPermission") // az engedélyeket a MainActivity kéri el a start() előtt
class BleRadarClient(context: Context) {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val DIST_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val INVALID = 0xFFFF
        private const val RECONNECT_DELAY_MS = 1500L
        private const val CLOSE_THRESHOLD_MM = 500   // ennél közelebbi utolsó mérés után...
        private const val CLOSE_HOLD_MS = 2000L      // ...ennyi ideig "túl közel"-nek vesszük az érvénytelent
    }

    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val handler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(RadarState())
    val state: StateFlow<RadarState> = _state.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var running = false
    private var lastValidMm = Int.MAX_VALUE
    private var lastValidAt = 0L

    // ---------- Nyilvános API ----------

    fun start() {
        running = true
        if (adapter == null || !adapter.isEnabled) {
            _state.value = RadarState(ConnStatus.BT_OFF)
            return
        }
        if (gatt != null) return
        startScan()
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        stopScan()
        gatt?.close()
        gatt = null
        _state.value = RadarState()
    }

    // ---------- Szkennelés ----------

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            _state.value = RadarState(ConnStatus.BT_OFF)
            return
        }
        if (scanning) return
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, scanCallback)
        scanning = true
        _state.value = RadarState(ConnStatus.SCANNING)
    }

    private fun stopScan() {
        if (!scanning) return
        adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        scanning = false
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            stopScan()
            connect(result.device)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            scheduleReconnect()
        }
    }

    // ---------- Kapcsolódás ----------

    private fun connect(device: BluetoothDevice) {
        _state.value = RadarState(ConnStatus.CONNECTING)
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun scheduleReconnect() {
        handler.postDelayed({ if (running) startScan() }, RECONNECT_DELAY_MS)
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> g.discoverServices()
                BluetoothProfile.STATE_DISCONNECTED -> handler.post {
                    g.close()
                    if (gatt === g) gatt = null
                    _state.value = RadarState()
                    if (running) scheduleReconnect()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val ch = g.getService(SERVICE_UUID)?.getCharacteristic(DIST_UUID)
            val cccd = ch?.getDescriptor(CCCD_UUID)
            if (status != BluetoothGatt.GATT_SUCCESS || ch == null || cccd == null) {
                g.disconnect()
                return
            }
            g.setCharacteristicNotification(ch, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                lastValidMm = Int.MAX_VALUE
                _state.value = RadarState(ConnStatus.CONNECTED)
            } else {
                g.disconnect()
            }
        }

        // Android 13+
        override fun onCharacteristicChanged(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
        ) {
            handleData(value)
        }

        // Android 12 és régebbi
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            characteristic.value?.let { handleData(it) }
        }
    }

    // ---------- Adatfeldolgozás ----------

    private fun handleData(value: ByteArray) {
        if (value.size < 2) return
        val raw = (value[0].toInt() and 0xFF) or ((value[1].toInt() and 0xFF) shl 8)
        val now = System.currentTimeMillis()

        if (raw == INVALID) {
            // A holtérben (<~25 cm) a szenzor nem mér. Ha közvetlenül előtte még közel volt
            // az akadály, akkor nem "szabad", hanem "túl közel".
            val tooClose = lastValidMm <= CLOSE_THRESHOLD_MM && now - lastValidAt < CLOSE_HOLD_MS
            _state.value = RadarState(ConnStatus.CONNECTED, null, tooClose)
        } else {
            lastValidMm = raw
            lastValidAt = now
            _state.value = RadarState(ConnStatus.CONNECTED, raw, false)
        }
    }
}
