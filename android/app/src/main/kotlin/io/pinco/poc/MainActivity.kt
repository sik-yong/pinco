package io.pinco.poc

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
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
    var state = "꺼짐"
    var code: String? = null      // 등록 확인 숫자. 확인할 Mac이 연결된 동안만 있다
    var confirmed = false         // 이 휴대폰에서 등록을 승인했는지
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
    private lateinit var macHeading: TextView
    private lateinit var mac: TextView
    private lateinit var unregister: Button
    private lateinit var apps: TextView
    private lateinit var access: Button
    private var dialog: AlertDialog? = null
    private var dialogCode: String? = null
    private val prefs by lazy { getSharedPreferences("ble", MODE_PRIVATE) }
    private val registered get() = prefs.contains(PeripheralService.OWNER)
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
        action = button(style = android.R.style.Widget_Material_Button_Colored) {
            if (PocStatus.running) stopService(service()) else startSharing()
        }
        apps = bodyText()
        access = button {
            startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    NotificationRelay.component(this).flattenToString(),
                ),
            )
        }.apply { text = "알림 접근 설정 열기" }
        macHeading = heading("등록된 Mac", 16f)
        mac = bodyText()
        // 주로 쓰는 동작이 아니므로 테두리 없는 버튼으로 구분한다.
        unregister = button(android.R.style.Widget_Material_Button_Borderless) { confirmUnregister() }.apply { text = "등록 해제…" }
        log = bodyText()

        layout.addRow(heading("Pinco", 24f))
        layout.addRow(bodyText("선택한 앱의 새 알림을 등록한 Mac으로 보냅니다. 지금은 시험 단계라 앱 이름만 보내고 내용은 보내지 않습니다."), top = 8)
        layout.addRow(heading("Mac 연결", 16f), top = 24)
        layout.addRow(status, top = 4)
        layout.addRow(action, top = 12)
        layout.addRow(heading("알림을 보낼 앱", 16f), top = 24)
        layout.addRow(apps, top = 4)
        layout.addRow(access, top = 12)
        layout.addRow(button { startActivity(Intent(this, AppsActivity::class.java)) }.apply { text = "앱 선택" }, top = 12)
        layout.addRow(macHeading, top = 24)
        layout.addRow(mac, top = 4)
        layout.addRow(unregister, top = 12)
        layout.addRow(heading("최근 기록", 16f), top = 24)
        layout.addRow(log, top = 8)
        screen.addView(layout)
        setContentView(screen)
    }

    private fun button(style: Int = android.R.style.Widget_Material_Button, onClick: () -> Unit) = Button(this, null, 0, style).apply {
        isAllCaps = false
        minHeight = dp(48)
        minWidth = dp(48)
        setOnClickListener { onClick() }
    }

    private fun service(action: String? = null) = Intent(this, PeripheralService::class.java).setAction(action)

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
        // 연결을 켠 뒤에 설정에서 알림 접근을 허용하고 돌아온 경우.
        if (PocStatus.running) NotificationListenerService.requestRebind(NotificationRelay.component(this))
        render()
    }

    override fun onStop() {
        if (PocStatus.onChange === renderStatus) PocStatus.onChange = null
        closeDialog()
        super.onStop()
    }

    private fun render() {
        if (status.text.toString() != PocStatus.state) status.text = PocStatus.state
        val label = when {
            !registered -> if (PocStatus.running) "등록 취소" else "Mac 등록"
            PocStatus.running -> "연결 끄기"
            else -> "연결 켜기"
        }
        if (action.text.toString() != label) action.text = label
        mac.text = prefs.getString(PeripheralService.OWNER_NAME, null) ?: ""
        for (view in listOf(macHeading, mac, unregister)) view.visibility = if (registered) View.VISIBLE else View.GONE
        renderCode()
        val count = NotificationRelay.chosen(this).size
        val granted = getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(NotificationRelay.component(this))
        apps.text = when {
            count == 0 -> "선택한 앱이 없습니다. Mac에서 알림을 볼 앱을 고르세요."
            granted -> "앱 ${count}개를 선택했습니다."
            else -> "앱 ${count}개를 선택했습니다. 알림을 읽으려면 설정에서 Pinco의 알림 접근을 켜세요."
        }
        access.visibility = if (count > 0 && !granted) View.VISIBLE else View.GONE
        log.text = if (PocStatus.recent.isEmpty()) "아직 기록이 없습니다." else PocStatus.recent.joinToString("\n")
    }

    private fun renderCode() {
        val code = PocStatus.code?.takeUnless { PocStatus.confirmed }
        if (code == dialogCode) return
        closeDialog()
        if (code == null) return
        dialogCode = code
        dialog = AlertDialog.Builder(this)
            .setTitle("Mac에도 같은 숫자가 보이나요?")
            .setMessage("숫자가 모두 같을 때만 등록하세요.")
            .setView(digits(code))
            .setPositiveButton("등록") { _, _ ->
                startService(service(PeripheralService.ACTION_CONFIRM).putExtra(PeripheralService.EXTRA_CODE, code))
            }
            .setNegativeButton("취소") { _, _ -> stopService(service()) }
            .setCancelable(false)
            .show()
    }

    private fun digits(code: String) = bodyText(
        code.chunked(5).chunked(3).joinToString("\n") { it.joinToString("  ") },
    ).apply {
        textSize = 20f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setPadding(dp(24), dp(16), dp(24), 0)
        contentDescription = code.chunked(5).joinToString(", ") { it.toList().joinToString(" ") }
    }

    private fun closeDialog() {
        dialog?.dismiss()
        dialog = null
        dialogCode = null
    }

    private fun confirmUnregister() {
        AlertDialog.Builder(this)
            .setTitle("이 Mac의 등록을 해제할까요?")
            .setMessage("다시 연결하려면 휴대폰과 Mac에서 모두 등록해야 합니다.")
            .setPositiveButton("등록 해제") { _, _ -> startService(service(PeripheralService.ACTION_UNREGISTER)) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun startSharing() {
        val missing = BLE_PERMISSIONS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_NEARBY_DEVICES)
            return
        }
        startForegroundService(service(if (registered) null else PeripheralService.ACTION_REGISTER))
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
