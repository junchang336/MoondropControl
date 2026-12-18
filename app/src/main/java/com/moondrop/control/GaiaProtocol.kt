package com.moondrop.control

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 太空漫游第一代（Space Travel）的 EQ 预设。
 * 一代固件（EQ v1）只支持 3 个出厂预设，设置命令见 Gadgetbridge PR #3857。
 */
enum class EqPreset(val value: Int, val label: String) {
    REFERENCE(0, "Reference"),
    BASSHEAD(1, "Basshead"),
    MONITOR(2, "Monitor");

    companion object {
        fun fromValue(code: Int): EqPreset? = entries.firstOrNull { it.value == code }
    }
}

/**
 * 太空漫游第一代的触控动作配置。
 * 读写均为 feature=1 的 12 字节负载；每个动作字节 = (earbud << 4) | trigger。
 * earbud: 1=左耳 2=右耳 3=双耳；trigger: 0=关闭 1=单击 2=双击 3=三击 4=长按1秒 5=长按3秒。
 */
object TouchActionSpec {
    val labels = arrayOf("播放 / 暂停", "上一曲", "下一曲", "接听 / 挂断", "拨打电话", "语音助手", "切换降噪模式")
    private val readIndexes = intArrayOf(1, 2, 3, 6, 7, 8, 10)

    fun decode(payload: ByteArray): IntArray? {
        if (payload.size < 11) return null
        return IntArray(readIndexes.size) { i -> payload[readIndexes[i]].toInt() and 0xFF }
    }

    fun encode(actions: IntArray): ByteArray {
        require(actions.size == 7)
        return byteArrayOf(
            0x01,
            actions[0].toByte(), actions[1].toByte(), actions[2].toByte(),
            0x30, 0x30,
            actions[3].toByte(), actions[4].toByte(), actions[5].toByte(), actions[5].toByte(),
            actions[6].toByte(), actions[6].toByte()
        )
    }

    fun earbudLabel(value: Int): String = when ((value shr 4) and 0x0F) {
        1 -> "左耳"
        2 -> "右耳"
        3 -> "双耳"
        else -> "未知"
    }

    fun triggerLabel(value: Int): String = when (value and 0x0F) {
        0 -> "关闭"
        1 -> "单击"
        2 -> "双击"
        3 -> "三击"
        4 -> "长按 1 秒"
        5 -> "长按 3 秒"
        else -> "未知"
    }
}

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED }

/**
 * GAIA V3 frame over RFCOMM SPP.
 * PDU layout: vendor(2B BE) | commandValue(2B BE) | payload.
 * commandValue = feature << 9 | type << 7 | command.
 */
class GaiaFrame(val version: Int, val flags: Int, val pdu: ByteArray) {
    val vendor: Int
        get() = if (pdu.size >= 2) ((pdu[0].toInt() and 0xFF) shl 8) or (pdu[1].toInt() and 0xFF) else -1
    val commandValue: Int
        get() = if (pdu.size >= 4) ((pdu[2].toInt() and 0xFF) shl 8) or (pdu[3].toInt() and 0xFF) else -1
    val feature: Int
        get() = (commandValue shr 9) and 0x7F
    val type: Int
        get() = (commandValue shr 7) and 0x03
    val command: Int
        get() = commandValue and 0x7F
    val payload: ByteArray
        get() = if (pdu.size > 4) pdu.copyOfRange(4, pdu.size) else ByteArray(0)

    val summary: String
        get() {
            if (pdu.size < 4) return "短帧 ${Hex.of(pdu)}"
            val typeName = when (type) {
                0 -> "CMD"
                1 -> "NOTIFY"
                2 -> "RESP"
                3 -> "ERROR"
                else -> "?"
            }
            return "vendor=0x%04X feature=%d type=%s cmd=%d payload=%s".format(
                vendor, feature, typeName, command, Hex.of(payload)
            )
        }
}

/**
 * Streaming splitter for FF transport frames and bare PDUs.
 * Header: FF | version | flags | length (2 bytes when version>=4 and flag 0x02 set).
 * Length is the payload length; PDU length = length + 4 (vendor + commandValue).
 */
class GaiaFramer {
    private val buf = ArrayList<Byte>(128)
    private var version = 0
    private var flags = 0

    fun reset() {
        buf.clear()
        version = 0
        flags = 0
    }

    fun pending(): Int = buf.size

    fun feed(chunk: ByteArray, burstEnd: Boolean): List<GaiaFrame> {
        for (b in chunk) buf.add(b)
        val out = ArrayList<GaiaFrame>(2)
        while (true) {
            if (buf.size < 2) break
            val b0 = buf[0].toInt() and 0xFF
            val b1 = buf[1].toInt() and 0xFF
            if (b0 == 0xFF) {
                if (buf.size < 4) break
                val ver = b1
                val fl = buf[2].toInt() and 0xFF
                val lengthExtension = ver >= 4 && (fl and 0x02) != 0
                val header = if (lengthExtension) 5 else 4
                if (buf.size < header) break
                val length = if (lengthExtension) {
                    ((buf[3].toInt() and 0xFF) shl 8) or (buf[4].toInt() and 0xFF)
                } else {
                    buf[3].toInt() and 0xFF
                }
                val hasChecksum = (fl and 0x01) != 0
                val pduLen = length + 4
                val total = header + pduLen + if (hasChecksum) 1 else 0
                if (buf.size < total) break
                val pdu = ByteArray(pduLen)
                for (i in 0 until pduLen) pdu[i] = buf[header + i]
                consume(total)
                out.add(GaiaFrame(ver, fl, pdu))
                continue
            }
            if (b0 == 0x00 && b1 == 0x1D) {
                // Bare PDU: no length field; a burst normally contains exactly one frame.
                var cut = -1
                var i = 4
                while (i < buf.size) {
                    val v = buf[i].toInt() and 0xFF
                    if (v == 0xFF || (v == 0x00 && i + 1 < buf.size && (buf[i + 1].toInt() and 0xFF) == 0x1D)) {
                        cut = i
                        break
                    }
                    i++
                }
                if (cut > 0) {
                    val pdu = ByteArray(cut)
                    for (j in 0 until cut) pdu[j] = buf[j]
                    consume(cut)
                    out.add(GaiaFrame(0, 0, pdu))
                    continue
                }
                if (burstEnd) {
                    val pdu = ByteArray(buf.size)
                    for (j in pdu.indices) pdu[j] = buf[j]
                    consume(buf.size)
                    out.add(GaiaFrame(0, 0, pdu))
                    continue
                }
                break
            }
            // Skip unparseable byte.
            consume(1)
        }
        return out
    }

    private fun consume(n: Int) {
        repeat(n) { if (buf.isNotEmpty()) buf.removeAt(0) }
    }
}

object Hex {
    fun of(bytes: ByteArray): String = bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}

/**
 * Minimal GAIA V3 / RFCOMM client for Space Travel (first generation).
 *
 * 太空漫游一代经实机验证的能力（feature 列表 0/1/3/5/6）：
 *  - EQ 预设：feature 5 cmd 2 读、cmd 3 写（Reference / Basshead / Monitor）
 *  - 触控动作：feature 1 cmd 2 读、cmd 3 写（12 字节，见 TouchActionSpec）
 *  - 设备信息：feature 0 cmd 3/4/5（序列号 / 型号 / 固件）
 *  - 电量：尝试 feature 13 cmd 1，固件通常不响应
 *  - 降噪模式：一代固件不提供软件设置命令，只能由耳机按键或“切换降噪模式”触控动作切换
 */
class GaiaSpaceTravelClient(private val listener: Listener) {
    interface Listener {
        fun onLog(line: String)
        fun onConnectionState(state: ConnectionState, message: String)
        fun onDevice(name: String)
        fun onEqPreset(preset: EqPreset?)
        fun onTouchActions(actions: IntArray?)
        fun onDeviceInfo(firmware: String?, model: String?, serial: String?)
        fun onBattery(left: Int?, right: Int?)
        fun onBusy(busy: Boolean)
        fun onActionResult(message: String, ok: Boolean)
    }

    companion object {
        private const val TAG = "MoondropCtrl"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val VENDOR = 0x001D
        private const val FEATURE_BASIC = 0
        private const val FEATURE_TOUCH = 1
        private const val FEATURE_EQ = 5
        private const val FEATURE_BATTERY = 13

        private const val CMD_BASIC_GAIA_VERSION = 0
        private const val CMD_BASIC_SERIAL = 3
        private const val CMD_BASIC_MODEL = 4
        private const val CMD_BASIC_FIRMWARE = 5
        private const val CMD_SUPPORTED_FEATURES = 1
        private const val CMD_TOUCH_GET = 2
        private const val CMD_TOUCH_SET = 3
        private const val CMD_EQ_GET_PRESET = 2
        private const val CMD_EQ_SET_PRESET = 3
        private const val CMD_BATTERY_GET = 1

        // FF 01 00 00 | 00 0A | 03 00
        private val HANDSHAKE = byteArrayOf(
            0xFF.toByte(), 0x01, 0x00, 0x00, 0x00, 0x0A, 0x03, 0x00
        )

        fun isSpaceTravelName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            val n = name.trim()
            if (n.equals("MOONDROP Space Travel", ignoreCase = true)) return true
            // Never match "SPACE TRAVEL 2" / "2 Ultra".
            return n.contains("space travel", ignoreCase = true) && !n.contains("2")
        }

        fun isSpaceTravel(device: BluetoothDevice): Boolean {
            val name = try {
                device.name
            } catch (_: SecurityException) {
                null
            }
            return isSpaceTravelName(name)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val frames = LinkedBlockingQueue<GaiaFrame>()
    private val framer = GaiaFramer()

    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var running = false

    @Volatile
    private var connected = false

    @Volatile
    private var connecting = false

    @Volatile
    private var supportedFeatures: Map<Int, Int> = emptyMap()

    private var reader: Thread? = null

    fun isConnected(): Boolean = connected
    fun isConnecting(): Boolean = connecting

    fun connect(device: BluetoothDevice) {
        if (connecting || connected) {
            log("忽略重复连接请求")
            return
        }
        connecting = true
        postBusy(true)
        postState(ConnectionState.CONNECTING, "正在连接耳机…")
        executor.execute {
            var s: BluetoothSocket? = null
            try {
                closeTransport()
                val adapter = BluetoothAdapter.getDefaultAdapter()
                adapter?.cancelDiscovery()
                s = openSocket(device)
                socket = s
                connected = true
                running = true
                frames.clear()
                framer.reset()
                startReader(s)
                val name = try {
                    device.name ?: device.address
                } catch (_: SecurityException) {
                    device.address
                }
                postDevice(name)
                postState(ConnectionState.CONNECTED, "已连接，正在读取耳机状态…")
                log("RFCOMM 已连接：$name")

                // 1) Handshake (documented FF 01 / vendor 000A negotiation).
                drainFrames()
                sendRaw(HANDSHAKE, "握手")
                val hs = waitFor(2500) { true }
                if (hs != null) {
                    log("握手响应：${hs.summary}")
                } else {
                    log("未收到握手响应，继续尝试 GAIA 命令")
                }

                // 2) Capability query.
                val caps = sendQuery(FEATURE_BASIC, CMD_SUPPORTED_FEATURES, 1200)
                if (caps != null) {
                    log("能力查询响应：${caps.summary}")
                    supportedFeatures = parseSupportedFeatures(caps.payload)
                    if (supportedFeatures.isNotEmpty()) {
                        log("耳机能力：${formatFeatures(supportedFeatures)}")
                    } else {
                        log("能力响应的负载无法解析：${Hex.of(caps.payload)}")
                    }
                } else {
                    log("能力查询无响应")
                }

                // 3) Read current state: device info, EQ preset, touch actions, best-effort battery.
                readDeviceInfoInternal(650)
                readEqInternal(900)
                readTouchInternal(900)
                readBatteryInternal(900)

                postState(
                    if (connected) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED,
                    when {
                        !connected -> "连接已中断"
                        else -> "已连接"
                    }
                )
                postActionResult("已连接：已读取设备信息、EQ 预设与触控配置", true)
            } catch (e: Exception) {
                log("连接失败：${e.javaClass.simpleName}: ${e.message}")
                try {
                    s?.close()
                } catch (_: Exception) {
                }
                closeTransport()
                connected = false
                running = false
                postState(ConnectionState.DISCONNECTED, "连接失败：${friendly(e)}")
                postEqPreset(null)
                postTouchActions(null)
                postDeviceInfo(null, null, null)
                postBattery(null, null)
                postActionResult("连接失败，请检查耳机是否已被其他应用占用", false)
            } finally {
                connecting = false
                postBusy(false)
            }
        }
    }

    fun disconnect() {
        if (!connected && !connecting) return
        closeTransport()
        connected = false
        running = false
        connecting = false
        postState(ConnectionState.DISCONNECTED, "已断开")
        postEqPreset(null)
        postTouchActions(null)
        postDeviceInfo(null, null, null)
        postBattery(null, null)
        postBusy(false)
        log("已断开连接")
    }

    fun refreshBattery() {
        if (!connected) return
        executor.execute {
            postBusy(true)
            try {
                if (!readBatteryInternal(1500)) {
                    postBattery(null, null)
                    postActionResult("电量读取失败或耳机未返回电量", false)
                }
            } catch (e: Exception) {
                log("读取电量异常：${e.message}")
            } finally {
                postBusy(false)
            }
        }
    }

    fun refreshEq() {
        if (!connected) {
            postActionResult("尚未连接耳机", false)
            return
        }
        executor.execute {
            postBusy(true)
            try {
                val v = readEqInternal(1500)
                if (v != null) {
                    postActionResult("EQ 预设：${EqPreset.fromValue(v)?.label ?: "未知($v)"}", true)
                } else {
                    postEqPreset(null)
                    postActionResult("读取 EQ 预设超时或无响应", false)
                }
            } catch (e: Exception) {
                log("读取 EQ 异常：${e.message}")
            } finally {
                postBusy(false)
            }
        }
    }

    /**
     * 写入 EQ 预设。SET 无 ACK，写入后用 GET 回读校验。
     */
    fun setEqPreset(preset: EqPreset) {
        if (!connected) {
            postActionResult("尚未连接耳机", false)
            return
        }
        executor.execute {
            postBusy(true)
            try {
                drainFrames()
                sendRaw(
                    buildCommand(FEATURE_EQ, CMD_EQ_SET_PRESET, byteArrayOf(preset.value.toByte())),
                    "写入 EQ 预设 ${preset.label}"
                )
                Thread.sleep(300)
                val cur = readEqInternal(1500)
                when {
                    cur == null -> postActionResult("EQ 写入后回读超时，请重新读取确认", false)
                    cur == preset.value -> postActionResult("EQ 已切换为 ${preset.label}（回读校验通过）", true)
                    else -> postActionResult(
                        "EQ 回读为 ${EqPreset.fromValue(cur)?.label ?: "未知($cur)"}，与目标不一致", false
                    )
                }
            } catch (e: Exception) {
                log("设置 EQ 异常：${e.message}")
                postActionResult("EQ 设置失败：${e.message}", false)
            } finally {
                postBusy(false)
            }
        }
    }

    fun refreshTouchActions() {
        if (!connected) {
            postActionResult("尚未连接耳机", false)
            return
        }
        executor.execute {
            postBusy(true)
            try {
                val a = readTouchInternal(1500)
                if (a != null) {
                    postActionResult("已读取触控配置", true)
                } else {
                    postTouchActions(null)
                    postActionResult("读取触控配置超时或无响应", false)
                }
            } catch (e: Exception) {
                log("读取触控配置异常：${e.message}")
            } finally {
                postBusy(false)
            }
        }
    }

    /**
     * 写入触控配置（7 个动作的 (earbud<<4)|trigger），写入后用 GET 回读校验。
     */
    fun setTouchActions(actions: IntArray) {
        if (!connected) {
            postActionResult("尚未连接耳机", false)
            return
        }
        if (actions.size != 7) {
            postActionResult("触控配置格式错误", false)
            return
        }
        executor.execute {
            postBusy(true)
            try {
                drainFrames()
                val payload = TouchActionSpec.encode(actions)
                sendRaw(buildCommand(FEATURE_TOUCH, CMD_TOUCH_SET, payload), "写入触控配置")
                Thread.sleep(300)
                val cur = readTouchInternal(1500)
                when {
                    cur == null -> postActionResult("触控写入后回读超时，请重新读取确认", false)
                    cur.contentEquals(actions) -> postActionResult("触控配置已更新（回读校验通过）", true)
                    else -> postActionResult("触控回读与目标不一致，请重试", false)
                }
            } catch (e: Exception) {
                log("设置触控配置异常：${e.message}")
                postActionResult("触控设置失败：${e.message}", false)
            } finally {
                postBusy(false)
            }
        }
    }

    /**
     * 只读诊断：不发送任何设置命令，仅查询已公开且可安全读取的 GAIA 属性。
     */
    fun runDiagnostics() {
        if (!connected) {
            postActionResult("尚未连接耳机", false)
            return
        }
        executor.execute {
            if (!connected) return@execute
            postBusy(true)
            try {
                runDiagnosticsInternal()
            } catch (e: Exception) {
                log("诊断读取异常：${e.message}")
            } finally {
                postBusy(false)
            }
        }
    }

    private fun runDiagnosticsInternal() {
        log("=== 开始只读诊断（不会发送设置指令） ===")
        diagnosticRead(FEATURE_BASIC, CMD_BASIC_GAIA_VERSION, "GAIA 版本")
        diagnosticRead(FEATURE_BASIC, CMD_BASIC_SERIAL, "序列号")
        diagnosticRead(FEATURE_BASIC, CMD_BASIC_MODEL, "型号")
        diagnosticRead(FEATURE_BASIC, CMD_BASIC_FIRMWARE, "固件版本")
        diagnosticRead(FEATURE_EQ, 0, "EQ 状态")
        diagnosticRead(FEATURE_EQ, 1, "EQ 预设列表")
        diagnosticRead(FEATURE_EQ, CMD_EQ_GET_PRESET, "当前 EQ 预设")
        diagnosticRead(FEATURE_EQ, 4, "EQ 频段数")
        diagnosticRead(FEATURE_TOUCH, CMD_TOUCH_GET, "触控配置")
        diagnosticRead(FEATURE_BATTERY, CMD_BATTERY_GET, "电量")
        log("=== 只读诊断结束 ===")
    }

    private fun diagnosticRead(
        feature: Int, command: Int, label: String,
        payload: ByteArray = ByteArray(0)
    ) {
        val f = sendQuery(feature, command, 800, payload)
        if (f == null) {
            log("诊断 $label：无响应（feature=$feature cmd=$command）")
        } else {
            log("诊断 $label：${f.summary}")
        }
        // 耳机固件一次只处理一条命令，给下一条查询留出间隔。
        Thread.sleep(250)
    }

    private fun readDeviceInfoInternal(timeoutMs: Long) {
        val fw = queryText(FEATURE_BASIC, CMD_BASIC_FIRMWARE, timeoutMs)
        val model = queryText(FEATURE_BASIC, CMD_BASIC_MODEL, timeoutMs)
        val serial = queryText(FEATURE_BASIC, CMD_BASIC_SERIAL, timeoutMs)
        log("设备信息：固件=${fw ?: "未知"} 型号=${model ?: "未知"} 序列号=${serial ?: "未知"}")
        postDeviceInfo(fw, model, serial)
    }

    private fun queryText(feature: Int, command: Int, timeoutMs: Long): String? {
        val f = sendQuery(feature, command, timeoutMs) ?: return null
        if (f.type == 3) return null
        Thread.sleep(120)
        val text = String(f.payload, Charsets.US_ASCII).trim('\u0000', '\r', '\n', ' ')
        if (text.isEmpty()) return null
        if (text.any { it.code !in 0x20..0x7E }) return null
        return text
    }

    private fun readEqInternal(timeoutMs: Long): Int? {
        val f = sendQuery(FEATURE_EQ, CMD_EQ_GET_PRESET, timeoutMs)
        if (f == null) {
            log("EQ 预设查询无响应")
            return null
        }
        if (f.type == 3) {
            log("EQ 预设查询返回错误：${f.summary}")
            return null
        }
        val payload = f.payload
        if (payload.isEmpty()) {
            log("EQ 预设响应负载为空")
            return null
        }
        val value = payload[0].toInt() and 0xFF
        postEqPreset(EqPreset.fromValue(value)?.value ?: value)
        log("EQ 预设回读：${EqPreset.fromValue(value)?.label ?: "未知($value)"}（payload=${Hex.of(payload)}）")
        return value
    }

    private fun readTouchInternal(timeoutMs: Long): IntArray? {
        val f = sendQuery(FEATURE_TOUCH, CMD_TOUCH_GET, timeoutMs)
        if (f == null) {
            log("触控配置查询无响应")
            return null
        }
        if (f.type == 3) {
            log("触控配置查询返回错误：${f.summary}")
            return null
        }
        val payload = f.payload
        val actions = TouchActionSpec.decode(payload)
        if (actions == null) {
            log("触控配置响应过短：${Hex.of(payload)}")
            return null
        }
        postTouchActions(actions)
        log("触控配置回读：${actions.joinToString(", ") { "(${TouchActionSpec.earbudLabel(it)}/${TouchActionSpec.triggerLabel(it)})" }}（payload=${Hex.of(payload)}）")
        return actions
    }

    private fun openSocket(device: BluetoothDevice): BluetoothSocket {
        val attempts = ArrayList<Pair<String, () -> BluetoothSocket>>()
        attempts.add("SPP UUID 安全" to { device.createRfcommSocketToServiceRecord(SPP_UUID) })
        attempts.add("SPP UUID 不安全" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) })
        attempts.add("RFCOMM 通道 16 安全" to { createChannelSocket(device, 16, false) })
        attempts.add("RFCOMM 通道 16 不安全" to { createChannelSocket(device, 16, true) })
        attempts.add("RFCOMM 通道 1 安全" to { createChannelSocket(device, 1, false) })
        attempts.add("RFCOMM 通道 1 不安全" to { createChannelSocket(device, 1, true) })

        var lastError: Exception? = null
        for ((label, factory) in attempts) {
            val candidate = try {
                factory()
            } catch (e: Exception) {
                log("$label：创建 socket 失败（${e.javaClass.simpleName}: ${e.message}）")
                lastError = e
                continue
            }
            try {
                log("尝试连接：$label")
                candidate.connect()
                log("$label：连接成功")
                return candidate
            } catch (e: Exception) {
                log("$label：失败（${e.javaClass.simpleName}: ${e.message}）")
                try {
                    candidate.close()
                } catch (_: Exception) {
                }
                lastError = e
            }
        }
        throw IOException(lastError?.message ?: "所有 RFCOMM 连接方式均失败", lastError)
    }

    private fun createChannelSocket(device: BluetoothDevice, channel: Int, insecure: Boolean): BluetoothSocket {
        val methodName = if (insecure) "createInsecureRfcommSocket" else "createRfcommSocket"
        val method = device.javaClass.getMethod(methodName, Int::class.javaPrimitiveType)
        return method.invoke(device, channel) as BluetoothSocket
    }

    private fun startReader(s: BluetoothSocket) {
        reader = Thread({
            try {
                val input = s.inputStream
                val buf = ByteArray(512)
                while (running) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    val chunk = buf.copyOf(n)
                    log("RX($n) ${Hex.of(chunk)}")
                    val parsed = framer.feed(chunk, true)
                    for (f in parsed) {
                        log("帧：${f.summary}")
                        frames.offer(f)
                    }
                }
                if (running) {
                    log("RFCOMM 读取结束（对端关闭或连接中断）")
                    connected = false
                    running = false
                    postState(ConnectionState.DISCONNECTED, "连接已中断")
                    postEqPreset(null)
                    postTouchActions(null)
                    postBattery(null, null)
                }
            } catch (e: Exception) {
                if (running) {
                    log("RFCOMM 读取异常：${e.message}")
                    connected = false
                    running = false
                    postState(ConnectionState.DISCONNECTED, "连接已中断")
                    postEqPreset(null)
                    postTouchActions(null)
                    postBattery(null, null)
                }
            }
        }, "GaiaRfcomm-Reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun readBatteryInternal(timeoutMs: Long): Boolean {
        val f = sendQuery(FEATURE_BATTERY, CMD_BATTERY_GET, timeoutMs)
        if (f == null) {
            log("电量查询无响应（feature 13 未在耳机能力表中声明）")
            postBattery(null, null)
            return false
        }
        if (f.type == 3) {
            log("电量查询返回错误：${f.summary}")
            postBattery(null, null)
            return false
        }
        val state = parseBattery(f.payload)
        postBattery(state.first, state.second)
        log("电量回读：左=${state.first ?: "未知"} 右=${state.second ?: "未知"}（payload=${Hex.of(f.payload)}）")
        return state.first != null || state.second != null
    }

    private fun parseSupportedFeatures(payload: ByteArray): Map<Int, Int> {
        if (payload.isEmpty()) return emptyMap()
        val map = LinkedHashMap<Int, Int>()
        // The response starts with a status byte; some variants omit it.
        var i = if (payload.size % 2 == 1) 1 else 0
        while (i + 1 < payload.size) {
            map[payload[i].toInt() and 0xFF] = payload[i + 1].toInt() and 0xFF
            i += 2
        }
        return map
    }

    private fun formatFeatures(features: Map<Int, Int>): String =
        features.entries.joinToString(", ") { "${featureName(it.key)} v${it.value}" }

    private fun featureName(feature: Int): String = when (feature) {
        0 -> "设备管理"
        1 -> "触控"
        2 -> "旧版 ANC"
        3 -> "语音助手"
        5 -> "EQ"
        6 -> "升级"
        8 -> "音频管理"
        13 -> "电量"
        32 -> "ANC V2"
        else -> "Feature $feature"
    }

    private fun parseBattery(payload: ByteArray): Pair<Int?, Int?> {
        var left: Int? = null
        var right: Int? = null
        // (id, level) pairs. Some responses prepend a status byte.
        var start = 0
        if (payload.size >= 3 && payload.size % 2 == 1) start = 1
        var i = start
        while (i + 1 < payload.size) {
            val id = payload[i].toInt() and 0xFF
            val level = payload[i + 1].toInt() and 0xFF
            if (level in 0..100) {
                if (id == 1) left = level
                if (id == 2) right = level
            }
            i += 2
        }
        return left to right
    }

    private fun sendQuery(
        feature: Int, command: Int, timeoutMs: Long,
        payload: ByteArray = ByteArray(0)
    ): GaiaFrame? {
        drainFrames()
        sendRaw(buildCommand(feature, command, payload), "查询 feature=$feature cmd=$command")
        return waitFor(timeoutMs) {
            it.vendor == VENDOR && it.feature == feature && it.command == command && it.type != 0
        }
    }

    private fun buildCommand(feature: Int, command: Int, payload: ByteArray): ByteArray {
        require(payload.size <= 255)
        val commandValue = (feature shl 9) or (0 shl 7) or (command and 0x7F)
        val out = ByteArray(8 + payload.size)
        out[0] = 0xFF.toByte()
        out[1] = 0x04
        out[2] = 0x00
        out[3] = payload.size.toByte()
        out[4] = 0x00
        out[5] = VENDOR.toByte()
        out[6] = (commandValue shr 8).toByte()
        out[7] = commandValue.toByte()
        payload.copyInto(out, 8)
        return out
    }

    private fun sendRaw(bytes: ByteArray, what: String) {
        val s = socket
        if (s == null || !connected) throw IOException("RFCOMM 未连接")
        log("TX $what：${Hex.of(bytes)}")
        val os = s.outputStream
        os.write(bytes)
        os.flush()
    }

    private fun waitFor(timeoutMs: Long, predicate: (GaiaFrame) -> Boolean): GaiaFrame? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return null
            val f = try {
                frames.poll(left, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return null
            } ?: return null
            if (predicate(f)) return f
        }
        return null
    }

    private fun drainFrames() {
        while (frames.poll() != null) {
            // discard stale responses before a new request
        }
    }

    private fun closeTransport() {
        running = false
        connected = false
        supportedFeatures = emptyMap()
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        try {
            reader?.interrupt()
        } catch (_: Exception) {
        }
        reader = null
        frames.clear()
        framer.reset()
    }

    private fun friendly(e: Exception): String {
        return when (e) {
            is SecurityException -> "缺少蓝牙权限"
            is IOException -> e.message ?: "蓝牙通信失败"
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    private fun log(line: String) {
        Log.d(TAG, line)
        main.post { listener.onLog(line) }
    }

    private fun postState(state: ConnectionState, message: String) {
        main.post { listener.onConnectionState(state, message) }
    }

    private fun postDevice(name: String) {
        main.post { listener.onDevice(name) }
    }

    private fun postEqPreset(preset: Int?) {
        main.post { listener.onEqPreset(preset?.let { EqPreset.fromValue(it) }) }
    }

    private fun postTouchActions(actions: IntArray?) {
        main.post { listener.onTouchActions(actions?.copyOf()) }
    }

    private fun postDeviceInfo(firmware: String?, model: String?, serial: String?) {
        main.post { listener.onDeviceInfo(firmware, model, serial) }
    }

    private fun postBattery(left: Int?, right: Int?) {
        main.post { listener.onBattery(left, right) }
    }

    private fun postBusy(busy: Boolean) {
        main.post { listener.onBusy(busy) }
    }

    private fun postActionResult(message: String, ok: Boolean) {
        main.post { listener.onActionResult(message, ok) }
    }
}
