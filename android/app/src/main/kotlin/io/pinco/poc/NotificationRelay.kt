package io.pinco.poc

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Mac으로 보낼 알림 하나. 메모리에만 두고 기록하지 않는다. */
internal class Outgoing(val source: String, val app: String, val title: String, val body: String, val postedAt: Long)

/**
 * 사용자가 고른 앱의 새 알림만 [PeripheralService]에 넘긴다.
 * 무음·진행 중 알림은 manifest 필터로 시스템이 미리 거르고, 연결을 끄면 바인딩도 풀어 깨어나지 않는다.
 */
class NotificationRelay : NotificationListenerService() {
    // 같은 알림이 내용 변화 없이 다시 게시될 때 거르기 위한 해시. 본문은 두지 않는다.
    private val seen = object : LinkedHashMap<String, Int>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Int>) = size > 200
    }

    override fun onListenerConnected() {
        if (!PocStatus.running) requestUnbind()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val service = PeripheralService.active ?: return
        val name = sbn.packageName
        if (name == packageName || name !in chosen(this)) return
        val notification = sbn.notification
        val extras = notification.extras
        if (notification.flags and SKIPPED_FLAGS != 0 || extras.getInt(Notification.EXTRA_PROGRESS_MAX) > 0) return

        val message = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
            extras.getParcelableArray(Notification.EXTRA_MESSAGES, android.os.Parcelable::class.java),
        ).lastOrNull()
        if (message != null && message.senderPerson == null) return  // 사용자가 보낸 답장
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = (message?.text ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && body.isBlank()) return
        val hash = listOf(title, body, message?.timestamp).hashCode()
        if (seen.put(sbn.key, hash) == hash) return

        service.offer(Outgoing(name, label(name), title, body, sbn.postTime))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        seen.remove(sbn.key)
    }

    private fun label(name: String) = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(name, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        name
    }

    companion object {
        const val APPS = "apps"
        private const val SKIPPED_FLAGS = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE or
            Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_LOCAL_ONLY

        fun chosen(context: Context): Set<String> =
            context.getSharedPreferences("relay", MODE_PRIVATE).getStringSet(APPS, emptySet()).orEmpty()

        fun component(context: Context) = ComponentName(context, NotificationRelay::class.java)

        /**
         * 리스너를 실제로 풀었다가 다시 붙인다. 연결이 꺼진 동안 붙은 리스너는 rebind만으로는 "이미 연결됨"이라 무시되고,
         * 시스템은 인증번호를 보여도 되는 앱인지(Companion 연결 여부)를 붙는 순간에만 판단하므로 연결을 만든 뒤에도 쓴다.
         * 풀기는 켜짐 상태에서만 실제로 동작하므로 켜고, 풀고, 다시 붙인다.
         */
        fun rebind(context: Context) = component(context).let {
            requestRebind(it)
            requestUnbind(it)
            requestRebind(it)
        }
    }
}
