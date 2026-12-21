package io.pinco.poc

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.text.Collator

/** 알림을 보낼 앱 선택. 고르는 즉시 저장한다. 이미 고른 앱을 위에 두고, 이름으로 찾을 수 있다. */
class AppsActivity : Activity() {
    private class App(val id: String, val label: String, val icon: Drawable) {
        override fun toString() = label
    }

    private var apps: List<App> = emptyList()
    private lateinit var list: ListView
    private lateinit var status: TextView
    private lateinit var search: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = text("앱 목록을 불러오는 중…", 15f, R.color.pinco_secondary)
        search = EditText(this).apply {
            hint = "앱 이름 검색"
            textSize = 17f
            setTextColor(getColor(R.color.pinco_text))
            setHintTextColor(getColor(R.color.pinco_secondary))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            isSingleLine = true
            minHeight = dp(48)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = GradientDrawable().apply {
                setColor(getColor(R.color.pinco_card))
                cornerRadius = dp(24).toFloat()
            }
            isEnabled = false  // 목록을 다 읽은 뒤에 켠다
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = show()
            })
        }
        list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            divider = null
            isFastScrollEnabled = true
            clipToPadding = false
            setOnItemClickListener { _, _, position, _ ->
                val app = getItemAtPosition(position) as? App ?: return@setOnItemClickListener
                val now = NotificationRelay.chosen(this@AppsActivity)
                val next = if (isItemChecked(position)) now + app.id else now - app.id
                getSharedPreferences("relay", MODE_PRIVATE).edit().putStringSet(NotificationRelay.APPS, next).apply()
            }
        }
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("알림을 보낼 앱", 28f, R.color.pinco_text, bold = true).apply {
                isAccessibilityHeading = true
                setPadding(dp(28), dp(24), dp(28), dp(4))
            })
            addView(status.apply { setPadding(dp(28), 0, dp(28), dp(12)) })
            addView(search, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dp(16); marginEnd = dp(16); bottomMargin = dp(8) })
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
            setOnApplyWindowInsetsListener { view, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(safe.left, safe.top, safe.right, 0)
                list.setPadding(0, 0, 0, safe.bottom + dp(16))
                insets
            }
        }
        setContentView(screen)
        Thread {
            // 설치된 앱이 많으면 이름과 아이콘을 읽는 데 시간이 걸린다.
            val chosen = NotificationRelay.chosen(this)
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val loaded = packageManager.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.applicationInfo }.distinctBy { it.packageName }
                .filter { it.packageName != packageName }
                .map { App(it.packageName, it.loadLabel(packageManager).toString(), it.loadIcon(packageManager)) }
                .sortedWith(compareByDescending<App> { it.id in chosen }.thenBy(Collator.getInstance()) { it.label })
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                apps = loaded
                search.isEnabled = true
                show()
            }
        }.start()
    }

    /** 검색어에 맞는 앱만 보여 준다. 위치가 바뀌므로 체크 상태는 저장된 선택에서 다시 칠한다. */
    private fun show() {
        val query = search.text.toString().trim()
        val shown = if (query.isEmpty()) apps else apps.filter {
            it.label.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
        }
        val chosen = NotificationRelay.chosen(this)
        status.text = when {
            query.isEmpty() -> "선택한 앱의 새 알림만 Mac으로 보냅니다."
            shown.isEmpty() -> "‘$query’에 맞는 앱이 없습니다."
            else -> "앱 ${shown.size}개"
        }
        list.adapter = adapter(shown)
        list.clearChoices()
        shown.forEachIndexed { i, app -> list.setItemChecked(i, app.id in chosen) }
    }

    private fun adapter(apps: List<App>) = object : ArrayAdapter<App>(
        this, android.R.layout.simple_list_item_multiple_choice, apps,
    ) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = super.getView(position, convertView, parent) as CheckedTextView
            val icon = apps[position].icon
            icon.setBounds(0, 0, dp(36), dp(36))
            row.setCompoundDrawablesRelative(icon, null, null, null)
            row.compoundDrawablePadding = dp(16)
            row.textSize = 17f
            row.setTextColor(getColor(R.color.pinco_text))
            row.minHeight = dp(60)
            row.setPaddingRelative(dp(28), dp(8), dp(28), dp(8))
            return row
        }
    }

    private fun text(label: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = label
        textSize = size
        setTextColor(getColor(color))
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
