package com.midotheeng.cue

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow

/** Hears notifications (like Wallet's "payment sent") so a shortcut can end right after. */
class PayListener : NotificationListenerService() {
    companion object { val connected = MutableStateFlow(false) }

    override fun onListenerConnected() { connected.value = true }
    override fun onListenerDisconnected() { connected.value = false }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.isOngoing) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: n.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        CueService.instance?.onAppNotification(sbn.packageName, sbn.postTime, title)
    }
}
