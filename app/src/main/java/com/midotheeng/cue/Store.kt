package com.midotheeng.cue

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** A Quick Settings tile Shortcut can switch. `labels` are the names it may have on screen. */
data class Tile(val key: String, val name: String, val labels: List<String>)

object Tiles {
    val NFC = Tile("nfc", "NFC", listOf("NFC"))
    val BLUETOOTH = Tile("bt", "Bluetooth", listOf("Bluetooth"))
    val LOCATION = Tile("loc", "Location", listOf("Location", "GPS"))
    val HOTSPOT = Tile("hotspot", "Hotspot", listOf("Hotspot", "Mobile hotspot", "Wi-Fi hotspot"))
    val DND = Tile("dnd", "Do Not Disturb", listOf("Do Not Disturb", "Do not disturb", "DND"))
    val AIRPLANE = Tile("air", "Airplane mode", listOf("Airplane mode", "Aeroplane mode", "Flight mode"))
    val DATA = Tile("data", "Mobile data", listOf("Mobile data", "Cellular data"))
    val BUILT_IN = listOf(NFC, BLUETOOTH, LOCATION, HOTSPOT, DND, AIRPLANE, DATA)

    fun byKey(key: String): Tile =
        BUILT_IN.firstOrNull { it.key == key }
            ?: if (key.startsWith("custom:")) key.removePrefix("custom:").let { Tile(key, it, listOf(it)) }
            else Tile(key, key, listOf(key))

    fun custom(label: String) = Tile("custom:$label", label, listOf(label))
}

/**
 * One shortcut: while [appPackage] is open, keep [tiles] on.
 * Switch them back off when the app closes, when it posts a notification
 * (e.g. Wallet's "payment sent"), or after [timeoutSec] — whichever comes first.
 */
data class Shortcut(
    val id: String = UUID.randomUUID().toString(),
    val appPackage: String,
    val appLabel: String,
    val tiles: List<String>,
    val offOnLeave: Boolean = true,
    val offOnNotification: Boolean = false,
    val notifDelaySec: Int = 2,
    val timeoutSec: Int = 120,
    val onlyOffIfCueTurnedOn: Boolean = true,
    val enabled: Boolean = true,
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("pkg", appPackage); put("label", appLabel)
        put("tiles", JSONArray(tiles))
        put("leave", offOnLeave); put("notif", offOnNotification)
        put("notifDelay", notifDelaySec); put("timeout", timeoutSec)
        put("onlyOwn", onlyOffIfCueTurnedOn); put("enabled", enabled)
    }

    companion object {
        fun fromJson(o: JSONObject) = Shortcut(
            id = o.getString("id"),
            appPackage = o.getString("pkg"),
            appLabel = o.optString("label", o.getString("pkg")),
            tiles = o.getJSONArray("tiles").let { a -> List(a.length()) { a.getString(it) } },
            offOnLeave = o.optBoolean("leave", true),
            offOnNotification = o.optBoolean("notif", false),
            notifDelaySec = o.optInt("notifDelay", 2),
            timeoutSec = o.optInt("timeout", 120),
            onlyOffIfCueTurnedOn = o.optBoolean("onlyOwn", true),
            enabled = o.optBoolean("enabled", true),
        )
    }
}

const val WALLET_PKG = "com.google.android.apps.walletnfcrel"

object Store {
    private const val PREFS = "cue"
    private val _shortcuts = MutableStateFlow<List<Shortcut>>(emptyList())
    val shortcuts: StateFlow<List<Shortcut>> = _shortcuts
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log
    private val _cover = MutableStateFlow(true)
    val cover: StateFlow<Boolean> = _cover
    private var loaded = false

    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = p.getString("shortcuts", null)
        _shortcuts.value = if (raw == null) {
            // First run: the Wallet → NFC shortcut, ready to go.
            listOf(
                Shortcut(
                    appPackage = WALLET_PKG, appLabel = "Google Wallet",
                    tiles = listOf(Tiles.NFC.key), offOnLeave = true,
                    offOnNotification = false, notifDelaySec = 2, timeoutSec = 0,
                )
            ).also { save(ctx, it) }
        } else runCatching {
            JSONArray(raw).let { a -> List(a.length()) { Shortcut.fromJson(a.getJSONObject(it)) } }
        }.getOrDefault(emptyList())
        _log.value = runCatching {
            JSONArray(p.getString("log", "[]")).let { a -> List(a.length()) { a.getString(it) } }
        }.getOrDefault(emptyList())
        _cover.value = p.getBoolean("cover", true)
        if (!p.getBoolean("mig1", false)) {
            // v2: Wallet shortcut = NFC on while Wallet is open, off when it closes.
            val fixed = _shortcuts.value.map {
                if (it.appPackage == WALLET_PKG) it.copy(offOnLeave = true, offOnNotification = false, timeoutSec = 0) else it
            }
            _shortcuts.value = fixed
            save(ctx, fixed)
            p.edit().putBoolean("mig1", true).apply()
        }
    }

    private fun save(ctx: Context, list: List<Shortcut>) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("shortcuts", JSONArray().apply { list.forEach { put(it.toJson()) } }.toString())
            .apply()
    }

    fun upsert(ctx: Context, s: Shortcut) {
        val list = _shortcuts.value.toMutableList()
        val i = list.indexOfFirst { it.id == s.id }
        if (i >= 0) list[i] = s else list.add(s)
        _shortcuts.value = list
        save(ctx, list)
    }

    fun delete(ctx: Context, id: String) {
        val list = _shortcuts.value.filterNot { it.id == id }
        _shortcuts.value = list
        save(ctx, list)
    }

    /** The way of switching NFC that last worked on this phone: "qs_cover", "qs" or "settings". */
    fun nfcMethod(ctx: Context): String? =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("nfcMethod", null)

    fun setNfcMethod(ctx: Context, m: String?) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("nfcMethod", m).apply()
    }

    fun setCover(ctx: Context, on: Boolean) {
        _cover.value = on
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("cover", on).apply()
    }

    private val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)

    fun log(ctx: Context, msg: String) {
        val line = "${fmt.format(Date())}  $msg"
        val list = (listOf(line) + _log.value).take(80)
        _log.value = list
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("log", JSONArray(list).toString()).apply()
    }

    fun clearLog(ctx: Context) {
        _log.value = emptyList()
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("log", "[]").apply()
    }
}
