package io.pinco.poc

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.widget.ListView
import android.widget.TextView
import java.text.Collator

/** 알림을 보낼 앱 선택. 고르는 즉시 저장한다. 이미 고른 앱을 위에 둔다. */
class AppsActivity : Activity() {
    private class App(val id: String, val label: String, val icon: Drawable) {
        override fun toString() = label
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("relay", MODE_PRIVATE)
        val status = text("앱 목록을 불러오는 중…")
        val list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            divider = null
            isFastScrollEnabled = true
            clipToPadding = false
            addHeaderView(text("알림을 보낼 앱", 24f), null, false)
            addHeaderView(status, null, false)
            adapter = ArrayAdapter<App>(this@AppsActivity, 0)
            setOnApplyWindowInsetsListener { view, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(safe.left, safe.top + dp(16), safe.right, safe.bottom + dp(16))
                insets
            }
        }
        setContentView(list)
        Thread {
            // 설치된 앱이 많으면 이름과 아이콘을 읽는 데 시간이 걸린다.
            val chosen = NotificationRelay.chosen(this)
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = packageManager.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.applicationInfo }.distinctBy { it.packageName }
                .filter { it.packageName != packageName }
                .map { App(it.packageName, it.loadLabel(packageManager).toString(), it.loadIcon(packageManager)) }
                .sortedWith(compareByDescending<App> { it.id in chosen }.thenBy(Collator.getInstance()) { it.label })
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                status.text = "선택한 앱의 새 알림만 Mac으로 보냅니다."
                list.adapter = adapter(apps)
                apps.forEachIndexed { i, app -> list.setItemChecked(i + list.headerViewsCount, app.id in chosen) }
                list.setOnItemClickListener { _, _, position, _ ->
                    val app = list.getItemAtPosition(position) as? App ?: return@setOnItemClickListener
                    val now = NotificationRelay.chosen(this)
                    val next = if (list.isItemChecked(position)) now + app.id else now - app.id
                    prefs.edit().putStringSet(NotificationRelay.APPS, next).apply()
                }
            }
        }.start()
    }

    private fun adapter(apps: List<App>) = object : ArrayAdapter<App>(
        this, android.R.layout.simple_list_item_multiple_choice, apps,
    ) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = super.getView(position, convertView, parent) as CheckedTextView
            val icon = apps[position].icon
            icon.setBounds(0, 0, dp(32), dp(32))
            row.setCompoundDrawablesRelative(icon, null, null, null)
            row.compoundDrawablePadding = dp(16)
            row.minHeight = dp(56)
            row.setPaddingRelative(dp(24), dp(8), dp(24), dp(8))
            return row
        }
    }

    private fun text(label: String, size: Float = 16f) = TextView(this).apply {
        setTextAppearance(android.R.style.TextAppearance_Material_Body1)
        text = label
        textSize = size
        setPadding(dp(24), dp(8), dp(24), dp(8))
        if (size > 16f) {
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            isAccessibilityHeading = true
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
