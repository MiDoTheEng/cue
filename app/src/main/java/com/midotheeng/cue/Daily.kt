package com.midotheeng.cue

import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.URLEncoder
import java.util.Calendar

/** The "verse of the day" shortcut: a daily notification with one love verse, ready to send. */
data class DailyVerse(
    val enabled: Boolean = false,
    val hour: Int = 9,
    val minute: Int = 0,
    val name: String = "",
    val phone: String = "",
    val instagram: String = "",
    val added: Boolean = true,
)

object Daily {
    private const val PREFS = "daily"
    private const val CHANNEL = "verse"
    private val _cfg = MutableStateFlow(DailyVerse())
    val cfg: StateFlow<DailyVerse> = _cfg
    private var loaded = false

    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _cfg.value = DailyVerse(
            p.getBoolean("enabled", false), p.getInt("hour", 9), p.getInt("minute", 0),
            p.getString("name", "") ?: "", p.getString("phone", "") ?: "", p.getString("insta", "") ?: "",
            p.getBoolean("added", true),
        )
    }

    fun save(ctx: Context, c: DailyVerse) {
        _cfg.value = c
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", c.enabled).putInt("hour", c.hour).putInt("minute", c.minute)
            .putString("name", c.name).putString("phone", c.phone).putString("insta", c.instagram).putBoolean("added", c.added)
            .apply()
        schedule(ctx)
    }

    /** Digits only, with the country code (local UAE numbers starting with 0 get 971). */
    fun waNumber(raw: String): String {
        val t = raw.trim()
        var d = t.filter { it.isDigit() }
        if (t.startsWith("+")) return d
        if (d.startsWith("00")) return d.drop(2)
        if (d.startsWith("0")) d = "971" + d.drop(1)
        return d
    }

    /** One alarm a day, inexact so Android can batch it — no battery cost between alarms. */
    fun schedule(ctx: Context) {
        load(ctx)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            ctx, 1, Intent(ctx, VerseAlarm::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        am.cancel(pi)
        val c = _cfg.value
        if (!c.enabled || !c.added) return
        val at = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, c.hour); set(Calendar.MINUTE, c.minute)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 5_000) add(Calendar.DAY_OF_YEAR, 1)
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.timeInMillis, pi)
    }

    fun notifyToday(ctx: Context) {
        load(ctx)
        val c = _cfg.value
        val v = Verses.forDay()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "بيت اليوم", NotificationManager.IMPORTANCE_DEFAULT))

        fun action(code: Int, target: String) = PendingIntent.getActivity(
            ctx, code,
            Intent(ctx, SendVerseActivity::class.java).putExtra("to", target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val who = c.name.ifBlank { "" }
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(if (who.isBlank()) "بيت اليوم" else "بيت اليوم لـ $who")
            .setContentText("${v.first} …")
            .setStyle(NotificationCompat.BigTextStyle().bigText(v.message))
            .setAutoCancel(true)
            .setContentIntent(action(10, if (c.phone.isNotBlank()) "wa" else "ig"))
        if (c.phone.isNotBlank()) b.addAction(0, "واتساب", action(11, "wa"))
        if (c.instagram.isNotBlank()) b.addAction(0, "انستجرام", action(12, "ig"))
        runCatching { NotificationManagerCompat.from(ctx).notify(7, b.build()) }
    }

    fun sendWhatsApp(ctx: Context, v: Verse = Verses.forDay()): Boolean {
        val num = waNumber(_cfg.value.phone)
        val uri = Uri.parse("https://api.whatsapp.com/send?phone=$num&text=" + URLEncoder.encode(v.message, "UTF-8"))
        for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b", null)) {
            val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) i.setPackage(pkg)
            if (runCatching { ctx.startActivity(i) }.isSuccess) return true
        }
        return false
    }

    /** Instagram can't take text in a link, so the verse is copied and their chat opens — just paste. */
    fun sendInstagram(ctx: Context, v: Verse = Verses.forDay()): Boolean {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("verse", v.message))
        Toast.makeText(ctx, "البيت اتنسخ — الصقه في الشات", Toast.LENGTH_LONG).show()
        val user = _cfg.value.instagram.trim().removePrefix("@")
        val uri = Uri.parse(if (user.isBlank()) "https://www.instagram.com/direct/inbox/" else "https://ig.me/m/$user")
        for (pkg in listOf("com.instagram.android", null)) {
            val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) i.setPackage(pkg)
            if (runCatching { ctx.startActivity(i) }.isSuccess) return true
        }
        return false
    }
}

class VerseAlarm : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        Daily.notifyToday(ctx)
        Daily.schedule(ctx) // tomorrow
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) = Daily.schedule(ctx)
}

/** Invisible: opens WhatsApp / Instagram from the notification, then closes. */
class SendVerseActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Daily.load(this)
        NotificationManagerCompat.from(this).cancel(7)
        if (intent.getStringExtra("to") == "ig") Daily.sendInstagram(this) else Daily.sendWhatsApp(this)
        finish()
    }
}
