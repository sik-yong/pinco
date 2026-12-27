package io.pinco.poc

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import android.view.View
import android.view.ViewGroup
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
    private lateinit var badge: TextView
    private lateinit var status: TextView
    private lateinit var macName: TextView
    private lateinit var appsValue: TextView
    private lateinit var accessRow: View
    private lateinit var codesRow: View
    private lateinit var macCard: View
    private lateinit var alertsCard: View
    private lateinit var macValue: TextView
    private var dialog: AlertDialog? = null
    private var dialogCode: String? = null
    private val prefs by lazy { getSharedPreferences("ble", MODE_PRIVATE) }
    private val registered get() = prefs.contains(PeripheralService.OWNER)
    private val companions by lazy { getSystemService(CompanionDeviceManager::class.java) }
    private val renderStatus: () -> Unit = ::render

    /// One UI 설정 화면처럼 큰 제목 아래 둥근 카드를 쌓는다. 색은 res/values*/colors.xml의 동적 색을 쓴다.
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
            setPadding(dp(16), dp(40), dp(16), dp(32))
        }
        layout.addRow(text("Pinco", 32f, bold = true).apply { isAccessibilityHeading = true; setPadding(dp(12), 0, 0, 0) })

        // 연결 상태 카드: 이 화면에서 가장 중요한 정보와 주 동작 하나만 둔다.
        badge = text("", 22f, bold = true).apply {
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        status = text("", 20f, bold = true).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        macName = text("", 15f, color = R.color.pinco_secondary)
        action = Button(this, null, 0, android.R.style.Widget_Material_Button_Colored).apply {
            isAllCaps = false
            textSize = 16f
            minHeight = dp(52)
            stateListAnimator = null
            background = rounded(color(R.color.pinco_accent), 26f)
            setTextColor(color(R.color.pinco_card))
            setOnClickListener { if (PocStatus.running) stopService(service()) else startSharing() }
        }
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(badge, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, 0, 0)
                addView(status); addView(macName)
            })
        }
        layout.addRow(card(head, action, gap = 20), top = 20)

        // 알림 카드
        appsValue = text("", 15f, color = R.color.pinco_secondary)
        val appsRow = row("알림을 보낼 앱", appsValue) { startActivity(Intent(this, AppsActivity::class.java)) }
        accessRow = row("알림 접근 허용", text("꺼짐", 15f, color = R.color.pinco_error)) {
            startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    NotificationRelay.component(this).flattenToString(),
                ),
            )
        }
        // Android는 인증번호가 든 알림 본문을 Companion 연결이 없는 앱에는 가린다(Android 15 이상).
        codesRow = row("인증번호 보내기", text("꺼짐", 15f, color = R.color.pinco_error)) { allowCodes() }
        alertsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(section("알림"))
            addView(card(appsRow, accessRow, codesRow), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        layout.addRow(alertsCard, top = 28)

        // 등록한 Mac 카드
        macValue = text("", 15f, color = R.color.pinco_secondary)
        val unregister = row("등록 해제", null, titleColor = R.color.pinco_error, chevron = false) { confirmUnregister() }
        macCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(section("Mac"))
            addView(card(row("등록된 Mac", macValue, chevron = false), unregister), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        layout.addRow(macCard, top = 28)

        layout.addRow(card(row("최근 기록", null) { showLog() }), top = 28)
        screen.addView(layout)
        setContentView(screen)
    }

    private fun color(id: Int) = getColor(id)

    private fun rounded(fill: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusDp * resources.displayMetrics.density
    }

    private fun text(label: String, size: Float, bold: Boolean = false, color: Int = R.color.pinco_text) = TextView(this).apply {
        text = label
        textSize = size
        setTextColor(color(color))
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun section(label: String) = text(label, 14f, bold = true, color = R.color.pinco_secondary).apply {
        isAccessibilityHeading = true
        setPadding(dp(12), 0, 0, 0)
    }

    /** 둥근 카드. 줄 사이에는 얇은 구분선을 둔다. */
    private fun card(vararg views: View, gap: Int = 0) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(color(R.color.pinco_card), 24f)
        clipToOutline = true
        val padded = gap > 0
        if (padded) setPadding(dp(20), dp(20), dp(20), dp(20))
        views.forEachIndexed { i, view ->
            if (i > 0 && !padded) addView(View(context).apply { setBackgroundColor(color(R.color.pinco_divider)) },
                LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(20); marginEnd = dp(20) })
            addView(view, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(gap) })
        }
    }

    /** 설정 화면의 한 줄: 제목, 오른쪽 값, 누를 수 있으면 ›. */
    private fun row(title: String, value: TextView?, titleColor: Int = R.color.pinco_text, chevron: Boolean = true,
                    onClick: (() -> Unit)? = null) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(20), dp(12), dp(20), dp(12))
        addView(text(title, 17f, color = titleColor), LinearLayout.LayoutParams(0, -2, 1f))
        // 값이 길거나 글씨가 커도 제목이 남도록 값은 줄의 절반까지만 쓴다.
        value?.let { addView(it.apply { gravity = Gravity.END; maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) }) }
        if (onClick != null) {
            if (chevron)
                addView(text("›", 20f, bold = true, color = R.color.pinco_secondary).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    setPadding(dp(8), 0, 0, dp(2))
                })
            isClickable = true
            isFocusable = true
            foreground = getDrawable(android.R.drawable.list_selector_background)
            setOnClickListener { onClick() }
        }
    }

    private fun showLog() {
        AlertDialog.Builder(this)
            .setTitle("최근 기록")
            .setMessage(if (PocStatus.recent.isEmpty()) "아직 기록이 없습니다." else PocStatus.recent.joinToString("\n"))
            .setPositiveButton("닫기", null)
            .show()
    }

    private fun service(action: String? = null) = Intent(this, PeripheralService::class.java).setAction(action)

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
        // 처음 꺼진 상태에만 안내를 바꾸고, 오류·복구 안내는 그대로 보여 준다.
        val state = if (!PocStatus.running && !registered && PocStatus.state == "꺼짐") "Mac 등록 필요" else PocStatus.state
        val shown = if (state == "꺼짐") "연결 꺼짐" else state
        if (status.text.toString() != shown) status.text = shown
        // 상태는 글자로 말하고, 색과 기호는 보조로만 쓴다.
        val problem = listOf("주세요", "실패", "없습니다", "필요", "못했").any { it in state }
        val (symbol, fg, bg) = when {
            state == "Mac과 연결됨" -> Triple("✓", R.color.pinco_accent, R.color.pinco_accent_soft)
            problem -> Triple("!", R.color.pinco_error, R.color.pinco_error_soft)
            else -> Triple("…", R.color.pinco_secondary, R.color.pinco_bg)
        }
        badge.text = symbol
        badge.setTextColor(color(fg))
        badge.background = rounded(color(bg), 24f)
        val name = prefs.getString(PeripheralService.OWNER_NAME, null)
        macName.text = name ?: "휴대폰과 Mac에서 함께 등록합니다"
        val label = when {
            !registered -> if (PocStatus.running) "등록 취소" else "Mac 등록"
            PocStatus.running -> "연결 끄기"
            else -> "연결 켜기"
        }
        if (action.text.toString() != label) action.text = label
        macValue.text = name ?: ""
        macCard.visibility = if (registered) View.VISIBLE else View.GONE
        // 알림 앱 고르기는 Mac과 연결된 뒤에만 보여 준다.
        alertsCard.visibility = if (state == "Mac과 연결됨") View.VISIBLE else View.GONE
        renderCode()
        val chosen = NotificationRelay.chosen(this)
        val granted = getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(NotificationRelay.component(this))
        appsValue.text = if (chosen.isEmpty()) "선택 안 함" else "${chosen.size}개"
        showRow(accessRow, chosen.isNotEmpty() && !granted)
        // Android 14 이하는 인증번호를 가리지 않고, Companion 기능이 없는 기기는 연결을 만들 수 없다.
        showRow(codesRow, registered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP) && !hasCompanion())
    }

    /** 카드 안의 줄과 그 위 구분선을 함께 보이거나 숨긴다. */
    private fun showRow(row: View, visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        row.visibility = v
        (row.parent as ViewGroup).run { getChildAt(indexOfChild(row) - 1).visibility = v }
    }

    private fun hasCompanion(): Boolean {
        val mac = prefs.getString(PeripheralService.OWNER, null) ?: return false
        return companions.myAssociations.any { it.deviceMacAddress?.toString().equals(mac, ignoreCase = true) }
    }

    /** 등록한 Mac을 Companion 기기로 연결한다. 시스템 승인 창에서 사용자가 허용해야 만들어진다. */
    private fun allowCodes() {
        val mac = prefs.getString(PeripheralService.OWNER, null) ?: return
        val request = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(mac).build())
            .setSingleDevice(true)
            .build()
        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(sender: IntentSender) {
                try {
                    startIntentSenderForResult(sender, REQUEST_COMPANION, null, 0, 0, 0)
                } catch (_: IntentSender.SendIntentException) {
                    PocStatus.note("인증번호 보내기를 켜지 못했습니다.")
                }
            }

            override fun onAssociationCreated(info: AssociationInfo) {
                // 승인 창이 열린 사이 등록을 해제했거나 다른 Mac으로 바뀌었으면 늦게 생긴 연결은 지운다.
                val current = prefs.getString(PeripheralService.OWNER, null)
                if (current == null || !current.equals(mac, ignoreCase = true) ||
                    !info.deviceMacAddress?.toString().equals(mac, ignoreCase = true)) {
                    runCatching { companions.disassociate(info.id) }
                    render()
                    return
                }
                PocStatus.note("인증번호 보내기 켜짐")
                // 시스템은 리스너가 붙는 순간에만 신뢰 여부를 판단하므로 다시 붙인다. 꺼져 있으면 켤 때 붙는다.
                if (PocStatus.running) NotificationRelay.rebind(this@MainActivity)
                render()
            }

            override fun onFailure(error: CharSequence?) {
                PocStatus.note("인증번호 보내기를 켜지 못했습니다.")
            }
        }
        try {
            companions.associate(request, mainExecutor, callback)
        } catch (e: RuntimeException) {  // 시스템이 요청 자체를 거절한 경우. 앱이 꺼지지 않게 한다
            PocStatus.note("인증번호 보내기를 켜지 못했습니다. (${e.javaClass.simpleName})")
        }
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

    private fun digits(code: String) = text(
        code.chunked(5).chunked(3).joinToString("\n") { it.joinToString("  ") }, 20f,
    ).apply {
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
        const val REQUEST_COMPANION = 2
    }
}
