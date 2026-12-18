package com.moondrop.control

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), GaiaSpaceTravelClient.Listener {

    companion object {
        private const val REQUEST_PERMISSIONS = 100
        private const val SCAN_TIMEOUT_MS = 15_000L
    }

    private lateinit var client: GaiaSpaceTravelClient
    private val mainHandler = Handler(Looper.getMainLooper())

    private var adapter: BluetoothAdapter? = null
    private var currentState = ConnectionState.DISCONNECTED
    private var currentEq: EqPreset? = null
    private var touchActions: IntArray? = null
    private var deviceFirmware: String? = null
    private var deviceModel: String? = null
    private var deviceSerial: String? = null
    private var busy = false
    private var pairing = false
    private var autoTouchTest = false
    private var pendingPermissionAction: (() -> Unit)? = null
    private var scanReceiver: BroadcastReceiver? = null
    private var bondReceiver: BroadcastReceiver? = null
    private var scanTimeout: Runnable? = null
    private var pairingAddress: String? = null

    private lateinit var tvStatus: TextView
    private lateinit var tvDevice: TextView
    private lateinit var dotStatus: TextView
    private lateinit var tvCurrentMode: TextView
    private lateinit var tvAction: TextView
    private lateinit var btnReference: Button
    private lateinit var btnBasshead: Button
    private lateinit var btnMonitor: Button
    private lateinit var btnConnect: Button
    private lateinit var btnDisconnect: Button
    private lateinit var btnScan: Button
    private lateinit var btnLogToggle: Button
    private lateinit var btnDiag: Button
    private lateinit var btnBle: Button
    private lateinit var btnBatteryRefresh: Button
    private var bleProbe: BleProbe? = null
    private lateinit var logContainer: ScrollView
    private lateinit var logText: TextView
    private lateinit var tvConnHint: TextView
    private lateinit var tvLeftValue: TextView
    private lateinit var tvLeftSub: TextView
    private lateinit var tvRightValue: TextView
    private lateinit var tvRightSub: TextView

    private val logBuffer = StringBuilder()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adapter = BluetoothAdapter.getDefaultAdapter()
        client = GaiaSpaceTravelClient(this)
        setContentView(buildUi())
        updateUi()
        appendLog("MOONDROP Control v0.2.0 启动")
        if (intent?.getBooleanExtra("auto_connect", false) == true) {
            appendLog("检测到调试启动参数，自动连接已配对耳机")
            mainHandler.postDelayed({ connectFlow() }, 700)
        }
        if (intent?.getBooleanExtra("auto_ble", false) == true) {
            appendLog("检测到调试启动参数，自动运行 BLE 探测")
            mainHandler.postDelayed({ startBleProbe() }, 1500)
        }
        if (intent?.getBooleanExtra("auto_touch_test", false) == true) {
            autoTouchTest = true
            appendLog("检测到调试启动参数，连接完成后将回写一次当前触控配置")
        }
    }

    private fun startBleProbe() {
        checkPermissionsAndRun {
            if (bleProbe == null) {
                bleProbe = BleProbe(this, object : BleProbe.Listener {
                    override fun onLog(line: String) {
                        appendLog(line)
                    }

                    override fun onFinished() {
                        updateUi()
                    }
                })
            }
            appendLog("请求 BLE 服务探测（只读）")
            bleProbe?.start()
            updateUi()
        }
    }

    // ---------------------------------------------------------------------
    // UI
    // ---------------------------------------------------------------------

    private fun buildUi(): View {
        val root = ScrollView(this).apply {
            setBackgroundColor(c(R.color.bg))
            isFillViewport = true
            clipToPadding = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(28))
        }
        root.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // Header ------------------------------------------------------------
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.START
        }
        brandRow.addView(textView("MOONDROP", 22f, c(R.color.text_primary), bold = true).apply {
            letterSpacing = 0.06f
        })
        brandRow.addView(textView(" Control", 22f, c(R.color.accent), bold = true))
        header.addView(brandRow)
        header.addView(textView("SPACE TRAVEL 专属控制", 11f, c(R.color.text_secondary)).apply {
            letterSpacing = 0.16f
        }, matchWrap(top = 6))

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dotStatus = textView("●", 13f, c(R.color.text_secondary))
        tvStatus = textView("未连接", 13f, c(R.color.text_primary), bold = true)
        tvDevice = textView("未选择设备", 12f, c(R.color.text_secondary)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END
        }
        statusRow.addView(dotStatus, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) })
        statusRow.addView(tvStatus, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        statusRow.addView(tvDevice, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        header.addView(statusRow, matchWrap(top = 16))
        content.addView(header, matchWrap(bottom = 18))

        // EQ card -----------------------------------------------------------
        val modeCard = card()
        val modeHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        modeHeader.addView(labelView("EQ 预设"), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        modeHeader.addView(textView("耳机回读", 11f, c(R.color.text_secondary)))
        modeCard.addView(modeHeader, matchWrap(bottom = 10))

        tvCurrentMode = textView("未知", 28f, c(R.color.text_primary), bold = true)
        modeCard.addView(tvCurrentMode, matchWrap(bottom = 6))
        tvAction = textView("连接耳机后读取当前 EQ 预设", 12f, c(R.color.text_secondary)).apply {
            setLineSpacing(0f, 1.25f)
        }
        modeCard.addView(tvAction, matchWrap(bottom = 16))

        val eqRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnReference = modeButton("Reference")
        btnBasshead = modeButton("Basshead")
        btnMonitor = modeButton("Monitor")
        eqRow.addView(btnReference, LinearLayout.LayoutParams(0, dp(62), 1f).apply {
            marginEnd = dp(5)
        })
        eqRow.addView(btnBasshead, LinearLayout.LayoutParams(0, dp(62), 1f).apply {
            marginStart = dp(5)
            marginEnd = dp(5)
        })
        eqRow.addView(btnMonitor, LinearLayout.LayoutParams(0, dp(62), 1f).apply {
            marginStart = dp(5)
        })
        modeCard.addView(eqRow)
        modeCard.addView(textView(
            "切换后约 0.3 秒自动回读校验；第一代固件仅支持这 3 个预设。",
            11f, c(R.color.text_secondary)
        ).apply { setLineSpacing(0f, 1.25f) }, matchWrap(top = 12))
        content.addView(modeCard, matchWrap(bottom = 14))

        // Connection card ---------------------------------------------------
        val connectionCard = card()
        connectionCard.addView(labelView("连接"), matchWrap(bottom = 12))

        val connectRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnConnect = actionButton(
            "连接耳机", ripple(rounded(c(R.color.accent), 14)), c(R.color.text_on_accent), 14f
        )
        btnDisconnect = actionButton(
            "断开", ripple(rounded(c(R.color.surface2), 14, c(R.color.stroke))),
            c(R.color.text_primary), 14f
        )
        connectRow.addView(btnConnect, LinearLayout.LayoutParams(0, dp(52), 1f).apply {
            marginEnd = dp(8)
        })
        connectRow.addView(btnDisconnect, LinearLayout.LayoutParams(dp(92), dp(52)))
        connectionCard.addView(connectRow, matchWrap(bottom = 10))

        val utilityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnScan = actionButton(
            "扫描附近设备", ripple(rounded(c(R.color.surface2), 12, c(R.color.stroke))),
            c(R.color.text_primary), 13f
        )
        btnLogToggle = actionButton(
            "通信日志", ripple(rounded(c(R.color.surface2), 12, c(R.color.stroke))),
            c(R.color.text_secondary), 13f
        )
        utilityRow.addView(btnScan, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            marginEnd = dp(6)
        })
        utilityRow.addView(btnLogToggle, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            marginStart = dp(6)
        })
        connectionCard.addView(utilityRow, matchWrap(bottom = 8))

        btnDiag = actionButton(
            "诊断读取（只读）", ripple(rounded(c(R.color.surface2), 12, c(R.color.stroke))),
            c(R.color.accent), 13f
        )
        connectionCard.addView(btnDiag, matchWrap(bottom = 10))

        btnBle = actionButton(
            "BLE 服务探测（只读）", ripple(rounded(c(R.color.surface2), 12, c(R.color.stroke))),
            c(R.color.accent), 13f
        )
        connectionCard.addView(btnBle, matchWrap(bottom = 10))

        tvConnHint = textView(
            "请先在系统蓝牙中配对耳机，再点击“连接耳机”。",
            11f, c(R.color.text_secondary)
        ).apply { setLineSpacing(0f, 1.25f) }
        connectionCard.addView(tvConnHint, matchWrap(bottom = 10))

        logContainer = ScrollView(this).apply {
            visibility = View.GONE
            background = rounded(c(R.color.surface2), 12, c(R.color.stroke))
            isVerticalScrollBarEnabled = true
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        logText = textView("", 10f, c(R.color.text_secondary), mono = true).apply {
            setLineSpacing(0f, 1.2f)
            setTextIsSelectable(true)
        }
        logContainer.addView(logText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        connectionCard.addView(logContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(168)
        ).apply {
            bottomMargin = dp(10)
        })

        connectionCard.addView(textView(
            "请先关闭官方 MOONDROP Link，避免两个应用占用同一个耳机控制连接。",
            11f, c(R.color.text_secondary)
        ).apply { setLineSpacing(0f, 1.25f) })
        content.addView(connectionCard, matchWrap(bottom = 14))

        // Battery card ------------------------------------------------------
        val batteryCard = card()
        val batteryHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        batteryHeader.addView(labelView("耳机电量"), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        btnBatteryRefresh = actionButton(
            "刷新", ripple(rounded(c(R.color.surface2), 10, c(R.color.stroke))),
            c(R.color.accent), 12f
        )
        batteryHeader.addView(btnBatteryRefresh, LinearLayout.LayoutParams(dp(60), dp(32)))
        batteryCard.addView(batteryHeader, matchWrap(bottom = 12))

        val batteryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val leftBox = batteryBox("左耳").also { box ->
            tvLeftValue = box.first
            tvLeftSub = box.second
        }
        val rightBox = batteryBox("右耳").also { box ->
            tvRightValue = box.first
            tvRightSub = box.second
        }
        batteryRow.addView(leftBox.third, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        })
        batteryRow.addView(rightBox.third, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6)
        })
        batteryCard.addView(batteryRow)
        batteryCard.addView(textView(
            "只显示耳机实际回报的数值，未收到时显示“暂不可用”。",
            11f, c(R.color.text_secondary)
        ), matchWrap(top = 12))
        content.addView(batteryCard, matchWrap(bottom = 14))

        // Extensions --------------------------------------------------------
        val extensionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val eqCard = extensionCard("触控设置", "7 个触控动作自定义")
        val settingsCard = extensionCard("设备信息", "固件 · 型号 · 序列号")
        extensionRow.addView(eqCard, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        })
        extensionRow.addView(settingsCard, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6)
        })
        content.addView(extensionRow, matchWrap(bottom = 18))

        content.addView(textView(
            "GAIA V3 · RFCOMM SPP · 仅适用于 Space Travel 第一代\nv0.2.0",
            11f, c(R.color.text_secondary)
        ).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
        })

        // Click listeners ---------------------------------------------------
        btnReference.setOnClickListener { requestEqPreset(EqPreset.REFERENCE) }
        btnBasshead.setOnClickListener { requestEqPreset(EqPreset.BASSHEAD) }
        btnMonitor.setOnClickListener { requestEqPreset(EqPreset.MONITOR) }

        btnConnect.setOnClickListener {
            if (currentState == ConnectionState.CONNECTED) {
                if (!busy && !pairing) {
                    appendLog("重新连接：先断开当前 RFCOMM 连接")
                    client.disconnect()
                    mainHandler.postDelayed({ connectFlow() }, 200)
                }
            } else {
                connectFlow()
            }
        }
        btnDisconnect.setOnClickListener {
            if (!busy && currentState == ConnectionState.CONNECTED) {
                client.disconnect()
            }
        }
        btnScan.setOnClickListener {
            if (currentState == ConnectionState.DISCONNECTED && !busy && !pairing) {
                checkPermissionsAndRun { startScan() }
            }
        }
        btnLogToggle.setOnClickListener {
            if (logContainer.visibility == View.VISIBLE) {
                logContainer.visibility = View.GONE
                btnLogToggle.text = "通信日志"
            } else {
                logContainer.visibility = View.VISIBLE
                btnLogToggle.text = "收起日志"
                scrollLogToBottom()
            }
        }
        btnDiag.setOnClickListener {
            if (currentState == ConnectionState.CONNECTED && !busy) {
                appendLog("请求只读诊断")
                client.runDiagnostics()
            } else {
                setConnHint("连接耳机后才能运行诊断读取。")
            }
        }
        btnBle.setOnClickListener { startBleProbe() }
        btnBatteryRefresh.setOnClickListener {
            if (currentState == ConnectionState.CONNECTED && !busy) {
                appendLog("请求刷新电量")
                client.refreshBattery()
            } else {
                setConnHint("连接耳机后才能读取电量")
            }
        }
        eqCard.setOnClickListener { showTouchDialog() }
        settingsCard.setOnClickListener { showDeviceInfoDialog() }

        return root
    }

    private fun c(resId: Int): Int = getColor(resId)

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
        ).toInt()
    }

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable {
        val drawable = GradientDrawable()
        drawable.shape = GradientDrawable.RECTANGLE
        drawable.cornerRadius = dp(radiusDp).toFloat()
        drawable.setColor(color)
        if (strokeColor != null) {
            drawable.setStroke(dp(1), strokeColor)
        }
        return drawable
    }

    private fun ripple(background: Drawable): Drawable {
        return RippleDrawable(ColorStateList.valueOf(Color.argb(40, 255, 255, 255)), background, null)
    }

    private fun textView(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        mono: Boolean = false
    ): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            typeface = Typeface.create(
                when {
                    mono -> "monospace"
                    bold -> "sans-serif-medium"
                    else -> "sans-serif"
                },
                Typeface.NORMAL
            )
            includeFontPadding = false
            setLineSpacing(0f, 1.15f)
        }
    }

    private fun labelView(text: String): TextView {
        return textView(text, 12f, c(R.color.text_secondary), bold = true).apply {
            letterSpacing = 0.08f
        }
    }

    private fun card(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c(R.color.surface), 20, c(R.color.stroke))
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
    }

    private fun actionButton(
        label: String,
        background: Drawable,
        textColor: Int,
        sizeSp: Float
    ): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(textColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            this.background = background
            stateListAnimator = null
            minimumHeight = 0
            minimumWidth = 0
            setPadding(dp(10), 0, dp(10), 0)
            gravity = Gravity.CENTER
        }
    }

    private fun modeButton(label: String): Button {
        return actionButton(
            label,
            ripple(rounded(c(R.color.surface2), 14, c(R.color.stroke))),
            c(R.color.text_primary),
            14f
        )
    }

    private fun batteryBox(label: String): Triple<TextView, TextView, LinearLayout> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c(R.color.surface2), 16)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        box.addView(textView(label, 12f, c(R.color.text_secondary)))
        val value = textView("—", 26f, c(R.color.text_primary), bold = true)
        box.addView(value, matchWrap(top = 6))
        val sub = textView("暂不可用", 11f, c(R.color.text_secondary))
        box.addView(sub, matchWrap(top = 2))
        return Triple(value, sub, box)
    }

    private fun extensionCard(title: String, subtitle: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ripple(rounded(c(R.color.surface), 18, c(R.color.stroke)))
            setPadding(dp(16), dp(16), dp(16), dp(16))
            isClickable = true
            isFocusable = true
        }
        card.addView(textView(title, 15f, c(R.color.text_primary), bold = true))
        card.addView(textView(subtitle, 11f, c(R.color.text_secondary)), matchWrap(top = 6))
        return card
    }

    private fun matchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }
    }

    // ---------------------------------------------------------------------
    // Permissions / scanning / connection
    // ---------------------------------------------------------------------

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun checkPermissionsAndRun(action: () -> Unit) {
        val missing = requiredPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            action()
        } else {
            pendingPermissionAction = action
            appendLog("请求蓝牙权限：${missing.joinToString()}")
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        val action = pendingPermissionAction
        pendingPermissionAction = null
        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (granted) {
            action?.invoke()
        } else {
            appendLog("蓝牙权限被拒绝")
            setConnHint("需要蓝牙权限才能扫描和连接耳机。")
            tvAction.text = "缺少蓝牙权限"
            tvAction.setTextColor(c(R.color.danger))
        }
    }

    private fun connectFlow() {
        if (currentState == ConnectionState.CONNECTING || busy || pairing) return
        checkPermissionsAndRun {
            val bluetooth = adapter
            if (bluetooth == null) {
                setConnHint("此设备不支持蓝牙。")
                return@checkPermissionsAndRun
            }
            if (!bluetooth.isEnabled) {
                setConnHint("请先开启手机蓝牙，然后重试。")
                tvAction.text = "手机蓝牙未开启"
                tvAction.setTextColor(c(R.color.danger))
                return@checkPermissionsAndRun
            }
            val bonded = findBondedSpaceTravel(bluetooth)
            if (bonded != null) {
                appendLog("发现已配对耳机：${safeName(bonded)}")
                connectTo(bonded)
            } else {
                appendLog("未找到已配对的 Space Travel，开始扫描")
                startScan()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun findBondedSpaceTravel(bluetooth: BluetoothAdapter): BluetoothDevice? {
        return try {
            bluetooth.bondedDevices.firstOrNull { GaiaSpaceTravelClient.isSpaceTravel(it) }
        } catch (e: SecurityException) {
            appendLog("读取已配对设备失败：${e.message}")
            null
        }
    }

    private fun safeName(device: BluetoothDevice): String {
        return try {
            device.name ?: device.address
        } catch (_: SecurityException) {
            device.address
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectTo(device: BluetoothDevice) {
        stopScan()
        stopBondReceiver()
        pairing = false
        setConnHint("正在建立 RFCOMM 控制连接…")
        client.connect(device)
    }

    private fun startScan() {
        if (currentState != ConnectionState.DISCONNECTED || busy || pairing) return
        val bluetooth = adapter ?: run {
            setConnHint("此设备不支持蓝牙。")
            return
        }
        stopScan()
        if (!bluetooth.isEnabled) {
            setConnHint("请先开启手机蓝牙，然后重试。")
            return
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_FOUND) return
                val device = deviceFromIntent(intent) ?: return
                val name = try {
                    device.name
                } catch (_: SecurityException) {
                    null
                } ?: intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
                if (!GaiaSpaceTravelClient.isSpaceTravelName(name)) return

                stopScan()
                val displayName = name ?: safeName(device)
                appendLog("扫描发现：$displayName")
                if (device.bondState == BluetoothDevice.BOND_BONDED) {
                    connectTo(device)
                } else {
                    startPairing(device)
                }
            }
        }
        scanReceiver = receiver
        val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            val started = bluetooth.startDiscovery()
            if (!started) {
                stopScan()
                setConnHint("无法开始扫描。请确认蓝牙已开启，并关闭其他正在扫描的应用。")
                return
            }
            appendLog("开始扫描附近蓝牙设备（15 秒）")
            setConnHint("正在扫描附近设备，请确保耳机已开机并在手机附近。")
            val runnable = Runnable {
                if (scanReceiver != null) {
                    stopScan()
                    appendLog("扫描超时：未发现 MOONDROP Space Travel")
                    setConnHint("未发现 MOONDROP Space Travel。请确认耳机已开机、靠近手机，并已与手机配对。")
                    tvAction.text = "未发现耳机"
                    tvAction.setTextColor(c(R.color.text_secondary))
                }
            }
            scanTimeout = runnable
            mainHandler.postDelayed(runnable, SCAN_TIMEOUT_MS)
        } catch (e: Exception) {
            scanReceiver = null
            try {
                unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            appendLog("扫描启动失败：${e.message}")
            setConnHint("扫描启动失败：${e.message}")
        }
    }

    private fun stopScan() {
        scanTimeout?.let { mainHandler.removeCallbacks(it) }
        scanTimeout = null
        val receiver = scanReceiver
        scanReceiver = null
        if (receiver != null) {
            try {
                unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
        try {
            adapter?.cancelDiscovery()
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPairing(device: BluetoothDevice) {
        if (pairing) return
        pairing = true
        pairingAddress = device.address
        setConnHint("正在配对：${safeName(device)}，请在系统弹窗中确认。")
        appendLog("尝试与 ${safeName(device)} 配对")
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val changed = deviceFromIntent(intent) ?: return
                if (changed.address != pairingAddress) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDING -> {
                        setConnHint("正在配对，请在系统弹窗中确认…")
                    }
                    BluetoothDevice.BOND_BONDED -> {
                        appendLog("配对成功：${safeName(changed)}")
                        stopBondReceiver()
                        pairing = false
                        connectTo(changed)
                    }
                    BluetoothDevice.BOND_NONE -> {
                        appendLog("配对失败或已取消")
                        stopBondReceiver()
                        pairing = false
                        setConnHint("配对失败或已取消，请在系统蓝牙设置中配对耳机。")
                        tvAction.text = "耳机配对失败"
                        tvAction.setTextColor(c(R.color.danger))
                        updateUi()
                    }
                }
            }
        }
        bondReceiver = receiver
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
            }
            val started = device.createBond()
            if (!started) {
                stopBondReceiver()
                pairing = false
                setConnHint("无法发起配对，请在系统蓝牙设置中手动配对耳机。")
            }
        } catch (e: Exception) {
            stopBondReceiver()
            pairing = false
            appendLog("配对启动失败：${e.message}")
            setConnHint("配对启动失败：${e.message}")
        }
        updateUi()
    }

    private fun stopBondReceiver() {
        val receiver = bondReceiver
        bondReceiver = null
        if (receiver != null) {
            try {
                unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
        pairingAddress = null
    }

    private fun deviceFromIntent(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun requestEqPreset(preset: EqPreset) {
        if (currentState != ConnectionState.CONNECTED || busy) return
        if (currentEq == null) {
            tvAction.text = "当前 EQ 未知，安全起见不发送切换指令"
            tvAction.setTextColor(c(R.color.danger))
            return
        }
        if (currentEq == preset) {
            tvAction.text = "当前已是 ${preset.label}"
            tvAction.setTextColor(c(R.color.success))
            return
        }
        appendLog("请求切换 EQ 预设：${preset.label}")
        client.setEqPreset(preset)
    }

    // ---------------------------------------------------------------------
    // State rendering
    // ---------------------------------------------------------------------

    private fun updateUi() {
        // 只有耳机真实回读过 EQ 预设，才允许下发切换。
        val enabledEq = currentState == ConnectionState.CONNECTED && !busy && currentEq != null
        btnReference.isEnabled = enabledEq
        btnBasshead.isEnabled = enabledEq
        btnMonitor.isEnabled = enabledEq
        btnReference.alpha = if (enabledEq) 1f else 0.45f
        btnBasshead.alpha = if (enabledEq) 1f else 0.45f
        btnMonitor.alpha = if (enabledEq) 1f else 0.45f
        styleModeButton(btnReference, currentEq == EqPreset.REFERENCE)
        styleModeButton(btnBasshead, currentEq == EqPreset.BASSHEAD)
        styleModeButton(btnMonitor, currentEq == EqPreset.MONITOR)

        val canConnect = !busy && !pairing && currentState != ConnectionState.CONNECTING
        btnConnect.isEnabled = canConnect
        btnConnect.alpha = if (canConnect) 1f else 0.45f
        btnConnect.text = when (currentState) {
            ConnectionState.CONNECTING -> "连接中…"
            ConnectionState.CONNECTED -> "重新连接"
            ConnectionState.DISCONNECTED -> if (pairing) "配对中…" else "连接耳机"
        }

        val canDisconnect = !busy && !pairing && currentState == ConnectionState.CONNECTED
        btnDisconnect.isEnabled = canDisconnect
        btnDisconnect.alpha = if (canDisconnect) 1f else 0.45f

        val canScan = !busy && !pairing && currentState == ConnectionState.DISCONNECTED
        btnScan.isEnabled = canScan
        btnScan.alpha = if (canScan) 1f else 0.45f
        btnLogToggle.isEnabled = true

        val canRefresh = currentState == ConnectionState.CONNECTED && !busy
        btnBatteryRefresh.isEnabled = canRefresh
        btnBatteryRefresh.alpha = if (canRefresh) 1f else 0.45f
        btnDiag.isEnabled = canRefresh
        btnDiag.alpha = if (canRefresh) 1f else 0.45f
        val canBle = !busy && !pairing && bleProbe?.isRunning != true
        btnBle.isEnabled = canBle
        btnBle.alpha = if (canBle) 1f else 0.45f
    }

    private fun styleModeButton(button: Button, selected: Boolean) {
        val bg = if (selected) c(R.color.accent) else c(R.color.surface2)
        button.background = ripple(rounded(bg, 14, if (selected) null else c(R.color.stroke)))
        button.setTextColor(if (selected) c(R.color.text_on_accent) else c(R.color.text_primary))
    }

    private fun setConnHint(message: String) {
        tvConnHint.text = message
    }

    // ---------------------------------------------------------------------
    // Client callbacks (always posted to the main thread by the client)
    // ---------------------------------------------------------------------

    override fun onLog(line: String) {
        appendLog(line)
    }

    override fun onConnectionState(state: ConnectionState, message: String) {
        currentState = state
        tvStatus.text = message
        when {
            state == ConnectionState.DISCONNECTED -> {
                dotStatus.setTextColor(c(R.color.text_secondary))
                tvStatus.setTextColor(c(R.color.text_secondary))
                if (message.startsWith("连接失败")) {
                    dotStatus.setTextColor(c(R.color.danger))
                    tvStatus.setTextColor(c(R.color.danger))
                    setConnHint("连接失败。请确认耳机已开机、仅在系统蓝牙中连接，并关闭官方 App 后重试。")
                } else if (message.contains("中断")) {
                    dotStatus.setTextColor(c(R.color.danger))
                    tvStatus.setTextColor(c(R.color.danger))
                    setConnHint("控制连接已中断。点击“连接耳机”可重新连接。")
                } else {
                    setConnHint("已断开控制连接。耳机可能仍与手机保持音频连接。")
                }
            }
            state == ConnectionState.CONNECTING -> {
                dotStatus.setTextColor(c(R.color.warning))
                tvStatus.setTextColor(c(R.color.warning))
                setConnHint("正在建立 RFCOMM 控制连接，请稍候…")
            }
            state == ConnectionState.CONNECTED -> {
                val unconfirmed = message.contains("未确认") || message.contains("待确认") || message.contains("验证")
                dotStatus.setTextColor(if (unconfirmed) c(R.color.warning) else c(R.color.success))
                tvStatus.setTextColor(if (unconfirmed) c(R.color.warning) else c(R.color.success))
                setConnHint("控制连接已建立。请保持官方 App 关闭，以便独占控制连接。")
            }
        }
        updateUi()
    }

    override fun onDevice(name: String) {
        tvDevice.text = name
        appendLog("当前设备：$name")
    }

    override fun onEqPreset(preset: EqPreset?) {
        currentEq = preset
        if (preset == null) {
            tvCurrentMode.text = "未知"
            tvCurrentMode.setTextColor(c(R.color.text_secondary))
        } else {
            tvCurrentMode.text = preset.label
            tvCurrentMode.setTextColor(c(R.color.text_primary))
        }
        updateUi()
    }

    override fun onTouchActions(actions: IntArray?) {
        touchActions = actions?.copyOf()
    }

    override fun onDeviceInfo(firmware: String?, model: String?, serial: String?) {
        deviceFirmware = firmware
        deviceModel = model
        deviceSerial = serial
    }

    override fun onBattery(left: Int?, right: Int?) {
        tvLeftValue.text = left?.let { "$it%" } ?: "—"
        tvLeftSub.text = if (left != null) "耳机回报" else "暂不可用"
        tvRightValue.text = right?.let { "$it%" } ?: "—"
        tvRightSub.text = if (right != null) "耳机回报" else "暂不可用"
    }

    override fun onBusy(busy: Boolean) {
        this.busy = busy
        if (busy) {
            tvAction.text = "正在与耳机通信…"
            tvAction.setTextColor(c(R.color.text_secondary))
        }
        updateUi()
        if (!busy && autoTouchTest && currentState == ConnectionState.CONNECTED && touchActions != null) {
            autoTouchTest = false
            val actions = touchActions!!.copyOf()
            appendLog("自动测试：回写当前触控配置 ${actions.joinToString(", ") { "%02X".format(it) }}")
            client.setTouchActions(actions)
        }
    }

    override fun onActionResult(message: String, ok: Boolean) {
        tvAction.text = message
        tvAction.setTextColor(c(if (ok) R.color.success else R.color.danger))
    }

    // ---------------------------------------------------------------------
    // Dialogs
    // ---------------------------------------------------------------------

    private fun showTouchDialog() {
        if (currentState != ConnectionState.CONNECTED || busy) {
            setConnHint("连接耳机并等待读取完成后才能编辑触控配置。")
            return
        }
        val actions = touchActions
        if (actions == null) {
            setConnHint("尚未读取到耳机触控配置，请重新连接后再试。")
            return
        }
        val earbudValues = intArrayOf(1, 2, 3)
        val earbudLabels = arrayOf("左耳", "右耳", "双耳")
        val triggerValues = intArrayOf(0, 1, 2, 3, 4, 5)
        val triggerLabels = arrayOf("关闭", "单击", "双击", "三击", "长按 1 秒", "长按 3 秒")

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(8))
        }
        val earSpinners = arrayOfNulls<Spinner>(7)
        val triggerSpinners = arrayOfNulls<Spinner>(7)
        for (i in 0 until 7) {
            val raw = actions[i]
            val earbudIndex = earbudValues.indexOf((raw shr 4) and 0x0F).coerceAtLeast(0)
            val triggerIndex = triggerValues.indexOf(raw and 0x0F).coerceAtLeast(0)

            container.addView(
                textView(TouchActionSpec.labels[i], 13f, c(R.color.text_primary), bold = true),
                matchWrap(top = if (i == 0) 0 else 10)
            )
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val earSpinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, earbudLabels).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                setSelection(earbudIndex)
            }
            val triggerSpinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, triggerLabels).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                setSelection(triggerIndex)
            }
            row.addView(earSpinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            row.addView(triggerSpinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            container.addView(row, matchWrap(top = 4))
            earSpinners[i] = earSpinner
            triggerSpinners[i] = triggerSpinner
        }
        container.addView(textView(
            "写入后会自动回读校验。「切换降噪模式」是耳机本地的降噪/通透切换动作，第一代固件不支持通过应用直接设置降噪模式。",
            11f, c(R.color.text_secondary)
        ).apply { setLineSpacing(0f, 1.25f) }, matchWrap(top = 14))

        val scroll = ScrollView(this).apply {
            addView(container, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        AlertDialog.Builder(this)
            .setTitle("触控设置")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("写入耳机") { _, _ ->
                val result = IntArray(7) { i ->
                    val earbud = earbudValues[(earSpinners[i]?.selectedItemPosition ?: 0).coerceIn(0, 2)]
                    val trigger = triggerValues[(triggerSpinners[i]?.selectedItemPosition ?: 0).coerceIn(0, 5)]
                    (earbud shl 4) or trigger
                }
                appendLog("请求写入触控配置：${result.joinToString(", ") { "%02X".format(it) }}")
                client.setTouchActions(result)
            }
            .show()
    }

    private fun showDeviceInfoDialog() {
        val message = buildString {
            appendLine("型号：${deviceModel ?: "—"}")
            appendLine("固件版本：${deviceFirmware ?: "—"}")
            appendLine("序列号：${deviceSerial ?: "—"}")
            appendLine("支持功能：EQ 预设、触控动作自定义")
            append("降噪模式：第一代固件不提供软件设置命令，可通过耳机按键或「切换降噪模式」触控动作切换。")
        }
        AlertDialog.Builder(this)
            .setTitle("设备信息")
            .setMessage(message)
            .setPositiveButton("关闭", null)
            .show()
    }

    // ---------------------------------------------------------------------
    // Logging / lifecycle
    // ---------------------------------------------------------------------

    private fun appendLog(line: String) {
        val stamped = "${timeFormat.format(Date())}  $line\n"
        logBuffer.append(stamped)
        if (logBuffer.length > 20_000) {
            logBuffer.delete(0, logBuffer.length - 15_000)
        }
        if (::logText.isInitialized) {
            logText.text = logBuffer
            if (logContainer.visibility == View.VISIBLE) scrollLogToBottom()
        }
    }

    private fun scrollLogToBottom() {
        logContainer.post { logContainer.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        stopScan()
        stopBondReceiver()
        mainHandler.removeCallbacksAndMessages(null)
        bleProbe?.stop()
        client.disconnect()
        super.onDestroy()
    }
}
