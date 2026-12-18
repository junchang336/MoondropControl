package com.moondrop.control

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.util.ArrayDeque

/**
 * 只读 BLE 探测：扫描附近 LE 广播，并对名称/地址匹配 Space Travel 的设备
 * 做 GATT 服务发现。只读取服务与特征列表，不进行任何写入。
 */
class BleProbe(context: Context, private val listener: Listener) {

    interface Listener {
        fun onLog(line: String)
        fun onFinished()
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()

    var isRunning: Boolean = false
        private set

    private var scanning = false
    private var connecting = false
    private var stopped = false
    private var currentDone = false
    private var gatt: BluetoothGatt? = null
    private var timeout: Runnable? = null
    private val seen = LinkedHashMap<String, String>()
    private val candidates = ArrayList<BluetoothDevice>()
    private val readQueue = ArrayDeque<BluetoothGattCharacteristic>()

    private val scanner: BluetoothLeScanner?
        get() = try {
            adapter?.bluetoothLeScanner
        } catch (_: Exception) {
            null
        }

    private val targetBondedAddress: String? by lazy {
        try {
            adapter?.bondedDevices?.firstOrNull {
                it.name?.contains("Space Travel", ignoreCase = true) == true
            }?.address
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post { handleScanResult(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (r in results) handler.post { handleScanResult(r) }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                if (stopped) return@post
                log("BLE 扫描失败，errorCode=$errorCode")
                stopScanInternal()
                onScanFinished()
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g != gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("BLE 状态变化：status=$status newState=$newState")
                }
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        log("BLE 已连接 ${safeAddress(g.device)}，开始发现服务")
                        connecting = false
                        cancelTimeout()
                        try {
                            g.discoverServices()
                        } catch (e: Exception) {
                            log("BLE discoverServices 异常：${e.message}")
                            finishCurrentDevice()
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        if (!currentDone) {
                            log("BLE 连接断开（status=$status）")
                            finishCurrentDevice()
                        }
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (g != gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("BLE 服务发现失败，status=$status")
                    finishCurrentDevice()
                    return@post
                }
                try {
                    val services = g.services
                    log("BLE 服务发现成功：${services.size} 个服务")
                    readQueue.clear()
                    for (service in services) {
                        log("BLE 服务 ${service.uuid}")
                        for (ch in service.characteristics) {
                            log(
                                "  BLE 特征 ${ch.uuid} properties=0x%02X permissions=0x%02X".format(
                                    ch.properties, ch.permissions
                                )
                            )
                            for (d in ch.descriptors) {
                                log("    BLE 描述符 ${d.uuid}")
                            }
                            if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                                readQueue.addLast(ch)
                            }
                        }
                    }
                    readNextCharacteristic(g)
                } catch (e: Exception) {
                    log("BLE 读取服务列表异常：${e.message}")
                    finishCurrentDevice()
                }
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            handler.post {
                if (g != gatt) return@post
                handleCharacteristicRead(g, characteristic, value, status)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT >= 33) return
            val value = characteristic.value ?: ByteArray(0)
            handler.post {
                if (g != gatt) return@post
                handleCharacteristicRead(g, characteristic, value, status)
            }
        }
    }

    private fun readNextCharacteristic(g: BluetoothGatt) {
        if (stopped) return
        val ch = readQueue.pollFirst()
        if (ch == null) {
            finishCurrentDevice()
            return
        }
        val ok = try {
            g.readCharacteristic(ch)
        } catch (e: Exception) {
            log("BLE 读取特征 ${ch.uuid} 异常：${e.message}")
            false
        }
        if (!ok) {
            log("BLE 读取特征 ${ch.uuid} 请求失败")
            readNextCharacteristic(g)
        }
    }

    private fun handleCharacteristicRead(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int
    ) {
        if (status == BluetoothGatt.GATT_SUCCESS) {
            log("BLE 读取 ${characteristic.uuid} = ${Hex.of(value)}")
        } else {
            log("BLE 读取 ${characteristic.uuid} 失败，status=$status")
        }
        readNextCharacteristic(g)
    }

    fun start() {
        if (isRunning) {
            log("BLE 探测已在进行中")
            return
        }
        stopped = false
        currentDone = false
        connecting = false
        seen.clear()
        candidates.clear()
        if (adapter == null) {
            log("BLE 探测：此设备不支持蓝牙")
            finishAndNotify()
            return
        }
        if (!adapter.isEnabled) {
            log("BLE 探测：蓝牙未开启")
            finishAndNotify()
            return
        }
        val sc = scanner
        if (sc == null) {
            log("BLE 探测：BLE 扫描器不可用")
            finishAndNotify()
            return
        }
        isRunning = true
        log("=== 开始 BLE 扫描（只读，8 秒） ===")
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            sc.startScan(null, settings, scanCallback)
            scanning = true
            handler.postDelayed({
                if (stopped) return@postDelayed
                stopScanInternal()
                onScanFinished()
            }, 8000)
        } catch (e: SecurityException) {
            log("BLE 扫描权限不足：${e.message}")
            finishAndNotify()
        } catch (e: Exception) {
            log("BLE 扫描启动异常：${e.message}")
            finishAndNotify()
        }
    }

    fun stop() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        stopScanInternal()
        val g = gatt
        gatt = null
        try {
            g?.disconnect()
        } catch (_: Exception) {
        }
        try {
            g?.close()
        } catch (_: Exception) {
        }
        isRunning = false
        scanning = false
        connecting = false
    }

    private fun handleScanResult(result: ScanResult) {
        if (stopped) return
        val device = result.device
        val address = safeAddress(device)
        val recordName = result.scanRecord?.deviceName
        val name = recordName ?: try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        val uuidList: List<ParcelUuid> = try {
            result.scanRecord?.serviceUuids ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        // 耳机 LE 广播可能使用位移后的名称（Space Travel -> Tqbdf!Usbwfm），
        // 且 LE 地址可能与经典蓝牙地址共享前缀，因此需要额外匹配规则。
        val shiftedName = try {
            name?.let { shiftedBack(it) } ?: ""
        } catch (_: Exception) {
            ""
        }
        val classicPrefix = targetBondedAddress?.substringBeforeLast(':') ?: ""
        val isTarget = name?.contains("moondrop", true) == true ||
            name?.contains("space travel", true) == true ||
            shiftedName.contains("space travel", true) ||
            address.equals(targetBondedAddress, true) ||
            (classicPrefix.isNotEmpty() && address.startsWith(classicPrefix, true)) ||
            uuidList.any {
                val u = it.uuid.toString().lowercase()
                u.startsWith("9eca") || u.startsWith("00001100") ||
                    u.startsWith("00001101") || u.startsWith("00001102") ||
                    u.startsWith("00001103")
            }
        val key = address
        if (!seen.containsKey(key)) {
            seen[key] = "addr=$address name=${name ?: "?"} rssi=${result.rssi}"
            if (isTarget) {
                candidates.add(device)
                log(
                    "BLE 发现匹配设备：${name ?: "?"} ($address) rssi=${result.rssi} " +
                        "位移名称=$shiftedName 经典前缀=$classicPrefix"
                )
            }
        }
    }

    private fun onScanFinished() {
        if (stopped) return
        log("BLE 扫描结束：发现 ${seen.size} 个设备，匹配候选 ${candidates.size} 个")
        for (item in seen.values) {
            log("  BLE 设备 $item")
        }
        if (candidates.isEmpty()) {
            log("未发现名称/地址匹配的 BLE 设备")
            finishAndNotify()
            return
        }
        connectNext()
    }

    private fun connectNext() {
        if (stopped) return
        if (candidates.isEmpty()) {
            finishAndNotify()
            return
        }
        val device = candidates.removeAt(0)
        currentDone = false
        connecting = true
        log("BLE 尝试连接：${safeName(device)} (${safeAddress(device)})")
        val t = Runnable {
            if (stopped || currentDone) return@Runnable
            log("BLE 连接/服务发现超时")
            finishCurrentDevice()
        }
        timeout = t
        handler.postDelayed(t, 7000)
        try {
            gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                log("BLE connectGatt 返回空")
                finishCurrentDevice()
            }
        } catch (e: SecurityException) {
            log("BLE 连接权限不足：${e.message}")
            finishCurrentDevice()
        } catch (e: Exception) {
            log("BLE 连接异常：${e.message}")
            finishCurrentDevice()
        }
    }

    private fun finishCurrentDevice() {
        if (stopped || currentDone) return
        currentDone = true
        connecting = false
        cancelTimeout()
        val g = gatt
        gatt = null
        if (g != null) {
            try {
                g.disconnect()
            } catch (_: Exception) {
            }
            try {
                g.close()
            } catch (_: Exception) {
            }
        }
        handler.postDelayed({
            if (!stopped) connectNext()
        }, 600)
    }

    private fun cancelTimeout() {
        timeout?.let { handler.removeCallbacks(it) }
        timeout = null
    }

    private fun stopScanInternal() {
        if (!scanning) return
        scanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    private fun finishAndNotify() {
        if (stopped) return
        isRunning = false
        log("=== BLE 探测结束 ===")
        listener.onFinished()
    }

    private fun shiftedBack(name: String): String {
        val out = StringBuilder(name.length)
        for (ch in name) {
            if (ch.code in 33..126) {
                out.append(((ch.code - 1).toChar()))
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun safeAddress(device: BluetoothDevice): String = try {
        device.address
    } catch (_: SecurityException) {
        "?"
    }

    private fun safeName(device: BluetoothDevice): String = try {
        device.name ?: "?"
    } catch (_: SecurityException) {
        "?"
    }

    private fun log(line: String) {
        Log.d("MoondropCtrl", line)
        listener.onLog(line)
    }
}
