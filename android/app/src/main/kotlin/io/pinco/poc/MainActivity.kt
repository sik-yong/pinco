package io.pinco.poc

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal val BLE_PERMISSIONS = arrayOf(
    Manifest.permission.BLUETOOTH_ADVERTISE,
    Manifest.permission.BLUETOOTH_CONNECT,
)

internal object PocStatus {
    var running = false
    var state = "테스트 중지됨"
    val recent = ArrayDeque<String>()
    var onChange: (() -> Unit)? = null

    fun update(state: String) {
        this.state = state
        note(state)
    }

    fun note(message: String) {
        if (recent.size == 8) recent.removeFirst()
        recent.addLast(message)
        Log.i("PincoPoC", message)
        onChange?.invoke()
    }
}

class MainActivity : Activity() {
    private lateinit var action: Button
    private lateinit var status: TextView
    private lateinit var log: TextView
    private val renderStatus: () -> Unit = ::render

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val screen = ScrollView(this).apply {
            setOnApplyWindowInsetsListener { view, insets ->
                val safeArea = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
                insets
            }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        status = bodyText().apply {
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        action = Button(this).apply {
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setOnClickListener {
                if (PocStatus.running) {
                    stopService(Intent(this@MainActivity, PeripheralService::class.java))
                } else {
                    startSharing()
                }
            }
        }
        log = bodyText()

        layout.addRow(heading("Pinco BLE 테스트", 24f))
        layout.addRow(bodyText("Mac으로 테스트 메시지를 보내려면 주변 기기 권한이 필요합니다."), top = 8)
        layout.addRow(heading("연결 상태", 16f), top = 24)
        layout.addRow(status, top = 4)
        layout.addRow(action, top = 12)
        layout.addRow(heading("최근 기록", 16f), top = 24)
        layout.addRow(log, top = 8)
        screen.addView(layout)
        setContentView(screen)
    }

    private fun bodyText(label: String = "") = TextView(this).apply {
        setTextAppearance(android.R.style.TextAppearance_Material_Body1)
        text = label
        textSize = 16f
    }

    private fun heading(label: String, size: Float) = bodyText(label).apply {
        textSize = size
        setTypeface(typeface, Typeface.BOLD)
        isAccessibilityHeading = true
    }

    private fun LinearLayout.addRow(view: View, top: Int = 0) {
        addView(view, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(top) })
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    override fun onStart() {
        super.onStart()
        PocStatus.onChange = renderStatus
        render()
    }

    override fun onStop() {
        if (PocStatus.onChange === renderStatus) PocStatus.onChange = null
        super.onStop()
    }

    private fun render() {
        if (status.text.toString() != PocStatus.state) status.text = PocStatus.state
        val label = if (PocStatus.running) "테스트 중지" else "테스트 시작"
        if (action.text.toString() != label) action.text = label
        log.text = if (PocStatus.recent.isEmpty()) "아직 기록이 없습니다." else PocStatus.recent.joinToString("\n")
    }

    private fun startSharing() {
        val missing = BLE_PERMISSIONS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_NEARBY_DEVICES)
            return
        }
        startForegroundService(Intent(this, PeripheralService::class.java))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grants)
        if (requestCode != REQUEST_NEARBY_DEVICES) return
        if (grants.isNotEmpty() && grants.all { it == PackageManager.PERMISSION_GRANTED }) startSharing()
        else PocStatus.update("앱 정보의 권한 설정에서 주변 기기를 허용해 주세요.")
    }

    private companion object {
        const val REQUEST_NEARBY_DEVICES = 1
    }
}
