package com.midotheeng.cue

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.nfc.NfcAdapter
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.PowerManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class CueService : AccessibilityService() {

    companion object {
        @Volatile var instance: CueService? = null
        val running = MutableStateFlow(false)
    }

    private data class Session(
        val shortcut: Shortcut,
        val startedAt: Long,
        val turnedOn: MutableSet<String> = mutableSetOf(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val toggleLock = Mutex()
    private lateinit var qs: QsToggler

    @Volatile private var busy = false
    private var session: Session? = null
    private var leaveJob: Job? = null
    private var notifJob: Job? = null
    private var timeoutJob: Job? = null

    /** Tiles still to switch off once the screen is on / phone is unlocked. */
    private val pendingOff = mutableSetOf<String>()

    private var ignored = setOf<String>()
    private var overlay: View? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> session?.let { endSession("screen off") }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> if (pendingOff.isNotEmpty()) {
                    scope.launch { delay(900); flushPending() }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        running.value = true
        qs = QsToggler(this)
        Store.load(this)
        ignored = buildSet {
            add("com.android.systemui"); add(packageName); add("android")
            runCatching {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .enabledInputMethodList.forEach { add(it.packageName) }
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenReceiver, f)
        Store.log(this, "Shortcut is on")
    }

    override fun onDestroy() {
        instance = null
        running.value = false
        runCatching { unregisterReceiver(screenReceiver) }
        removeCover()
        scope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (busy) return
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            e.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        val pkg = e.packageName?.toString()
        val s = session

        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != null && pkg !in ignored) {
            if (s != null && pkg == s.shortcut.appPackage) {
                leaveJob?.cancel(); leaveJob = null // came back / still here
                return
            }
            val match = Store.shortcuts.value.firstOrNull { it.enabled && it.appPackage == pkg }
            if (match != null) {
                if (s != null) endSession("switched to ${match.appLabel}")
                startSession(match)
                return
            }
        }
        if (s != null && s.shortcut.offOnLeave) scheduleLeaveCheck()
    }

    // ---- sessions -------------------------------------------------------

    private fun startSession(sc: Shortcut) {
        val s = Session(sc, System.currentTimeMillis())
        session = s
        pendingOff.removeAll(sc.tiles.toSet())
        Store.log(this, "${sc.appLabel} opened")
        scope.launch {
            val res = toggle(sc.tiles.map { Tiles.byKey(it) to true }, "${names(sc.tiles)} on")
            if (session !== s) return@launch
            sc.tiles.forEach { key ->
                val r = res[key]
                if (r == TileResult.CHANGED || (!sc.onlyOffIfCueTurnedOn && r != TileResult.NOT_FOUND)) s.turnedOn.add(key)
            }
            logResults(res, true)
            if (res.values.any { it == TileResult.FAILED } && isLocked()) {
                Store.log(this@CueService, "Phone is locked — unlock it if NFC didn't come on")
            }
        }
        timeoutJob?.cancel()
        if (sc.timeoutSec > 0) timeoutJob = scope.launch {
            delay(sc.timeoutSec * 1000L)
            if (session === s) endSession("time limit (${sc.timeoutSec}s)")
        }
    }

    private fun endSession(reason: String) {
        val s = session ?: return
        session = null
        leaveJob?.cancel(); notifJob?.cancel(); timeoutJob?.cancel()
        leaveJob = null; notifJob = null; timeoutJob = null
        val off = s.turnedOn.toList()
        Store.log(this, "${s.shortcut.appLabel} done: $reason")
        if (off.isEmpty()) return
        if (!isInteractive()) {
            pendingOff.addAll(off)
            Store.log(this, "Screen is off — will switch ${names(off)} off when it wakes")
            return
        }
        scope.launch {
            val res = toggle(off.map { Tiles.byKey(it) to false }, "${names(off)} off")
            logResults(res, false)
            val failed = res.filterValues { it == TileResult.FAILED || it == TileResult.NOT_FOUND }.keys
            if (failed.isNotEmpty() && isLocked()) {
                pendingOff.addAll(failed)
                Store.log(this@CueService, "Will try again after unlock")
            }
        }
    }

    private suspend fun flushPending() {
        if (pendingOff.isEmpty() || !isInteractive()) return
        val active = session?.shortcut?.tiles?.toSet() ?: emptySet()
        val off = pendingOff.filter { it !in active }
        pendingOff.clear()
        if (off.isEmpty()) return
        val res = toggle(off.map { Tiles.byKey(it) to false }, "${names(off)} off")
        logResults(res, false)
        val failed = res.filterValues { it == TileResult.FAILED || it == TileResult.NOT_FOUND }.keys
        if (failed.isNotEmpty() && isLocked()) pendingOff.addAll(failed)
    }

    private fun scheduleLeaveCheck() {
        if (leaveJob?.isActive == true) return
        val s = session ?: return
        leaveJob = scope.launch {
            delay(1200)
            if (session !== s || busy) return@launch
            if (!appVisible(s.shortcut.appPackage)) endSession("app closed")
        }
    }

    private fun appVisible(pkg: String): Boolean {
        val ws = runCatching { windows }.getOrNull() ?: return true
        var sawApp = false
        for (w in ws) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = runCatching { w.root }.getOrNull() ?: continue
            sawApp = true
            if (root.packageName?.toString() == pkg) return true
        }
        // If no app window could be read at all, don't guess "closed" (unless the screen is locked).
        return !sawApp && !isLocked()
    }

    /** Called by [PayListener] when any app posts a notification. */
    fun onAppNotification(pkg: String, postTime: Long, title: String) {
        val s = session ?: return
        if (pkg != s.shortcut.appPackage || !s.shortcut.offOnNotification) return
        if (postTime < s.startedAt) return
        notifJob?.cancel()
        notifJob = scope.launch {
            delay(s.shortcut.notifDelaySec * 1000L)
            if (session === s) endSession("notification “${title.take(40)}”")
        }
    }

    // ---- testing from the app ------------------------------------------

    fun test(tileKey: String) {
        scope.launch {
            val tile = Tiles.byKey(tileKey)
            val wasOn = qs.knownState(tile)
            Store.log(this@CueService, "Test: ${tile.name}")
            val first = toggle(listOf(tile to (wasOn != true)), "${tile.name} test")
            logResults(first, wasOn != true)
            if (first[tile.key] == TileResult.CHANGED) {
                delay(1500)
                val back = toggle(listOf(tile to (wasOn == true)), "${tile.name} back")
                logResults(back, wasOn == true)
            }
        }
    }

    // ---- toggling ---------------------------------------------------------

    private suspend fun toggle(targets: List<Pair<Tile, Boolean>>, label: String): Map<String, TileResult> =
        toggleLock.withLock {
            busy = true
            try {
                fast(targets)?.let { return@withLock it }
                val needsPanel = targets.any { (t, want) -> qs.knownState(t).let { it == null || it != want } }
                val useCover = needsPanel && Store.cover.value
                if (useCover) showCover(label)
                val res = runCatching { qs.apply(targets) }.getOrElse { t ->
                    Store.log(this, "Error: ${t.message}")
                    targets.associate { it.first.key to TileResult.FAILED }
                }.toMutableMap()
                delay(250)
                removeCover()

                val bad = targets.filter { res[it.first.key] == TileResult.NOT_FOUND || res[it.first.key] == TileResult.FAILED }
                if (res[Tiles.NFC.key] == TileResult.CHANGED) Store.setNfcMethod(this, if (useCover) "qs_cover" else "qs")
                qs.lastDump?.let { if (bad.isNotEmpty()) Store.log(this, "Panel showed: $it") }

                // Plan B: try the panel again without the cover (it can hide the tiles on some phones).
                if (bad.isNotEmpty() && useCover) {
                    delay(300)
                    Store.log(this, "Retrying without the cover")
                    val again = runCatching { qs.apply(bad) }.getOrDefault(emptyMap())
                    again.forEach { (k, r) -> if (r == TileResult.CHANGED || r == TileResult.ALREADY) res[k] = r }
                    if (again[Tiles.NFC.key] == TileResult.CHANGED) Store.setNfcMethod(this, "qs")
                    qs.lastDump?.let { d -> if (again.values.any { it == TileResult.NOT_FOUND }) Store.log(this, "Panel showed: $d") }
                }

                // Plan C for NFC: Android's own NFC switch screen.
                val nfc = targets.firstOrNull { it.first.key == Tiles.NFC.key }
                if (nfc != null && res[Tiles.NFC.key] != TileResult.CHANGED && res[Tiles.NFC.key] != TileResult.ALREADY) {
                    delay(300)
                    if (nfcViaSettings(nfc.second)) {
                        res[Tiles.NFC.key] = TileResult.CHANGED
                        Store.setNfcMethod(this, "settings")
                        Store.log(this, "NFC switched using the NFC settings switch")
                    }
                }
                res
            } finally {
                removeCover()
                delay(300)
                busy = false
            }
        }

    /**
     * NFC alone, and Shortcut already knows which way works on this phone: go straight to it,
     * so the screen only shows one thing. Returns null to fall back to trying everything.
     */
    private suspend fun fast(targets: List<Pair<Tile, Boolean>>): Map<String, TileResult>? {
        if (targets.size != 1 || targets[0].first.key != Tiles.NFC.key) return null
        val want = targets[0].second
        if (nfcOn() == want) return mapOf(Tiles.NFC.key to TileResult.ALREADY)
        val ok = when (Store.nfcMethod(this)) {
            "settings" -> nfcViaSettings(want)
            "qs" -> runCatching { qs.apply(targets) }.getOrNull()?.get(Tiles.NFC.key) == TileResult.CHANGED
            "qs_cover" -> {
                showCover(if (want) "NFC on" else "NFC off")
                try { runCatching { qs.apply(targets) }.getOrNull()?.get(Tiles.NFC.key) == TileResult.CHANGED }
                finally { delay(250); removeCover() }
            }
            else -> return null
        }
        if (ok) return mapOf(Tiles.NFC.key to TileResult.CHANGED)
        Store.log(this, "The usual way didn't work this time — trying the others")
        Store.setNfcMethod(this, null)
        delay(300)
        return null
    }

    private fun nfcOn(): Boolean? = runCatching { NfcAdapter.getDefaultAdapter(this)?.isEnabled }.getOrNull()

    /** Opens Android's NFC switch (a small panel, or the NFC settings page), flips it, and goes back. */
    private suspend fun nfcViaSettings(want: Boolean): Boolean {
        if (nfcOn() == want) return true
        if (isLocked()) { Store.log(this, "NFC settings can't open while locked"); return false }
        val actions = buildList {
            if (Build.VERSION.SDK_INT >= 29) add(Settings.Panel.ACTION_NFC)
            add(Settings.ACTION_NFC_SETTINGS)
        }
        for (action in actions) {
            val opened = runCatching {
                startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
            }.isSuccess
            if (!opened) continue
            var clicked = false
            for (i in 0 until 20) {
                delay(150)
                val sw = findSettingsSwitch() ?: continue
                if (sw.isChecked != want) {
                    clicked = (qs.clickable(sw) ?: sw).performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } else clicked = true
                break
            }
            var ok = false
            if (clicked) for (i in 0 until 15) { delay(150); if (nfcOn() == want) { ok = true; break } }
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(300)
            if (ok) return true
        }
        Store.log(this, "NFC settings switch didn't work either")
        return false
    }

    private fun findSettingsSwitch(): AccessibilityNodeInfo? {
        val roots = runCatching { windows.mapNotNull { it.root } }.getOrDefault(emptyList())
            .filter { it.packageName?.toString()?.contains("settings") == true }
        for (root in roots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            while (queue.isNotEmpty() && seen < 2000) {
                val n = queue.removeFirst(); seen++
                if (n.isCheckable && n.isVisibleToUser) return n
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun logResults(res: Map<String, TileResult>, on: Boolean) {
        res.forEach { (key, r) ->
            val n = Tiles.byKey(key).name
            val w = if (on) "on" else "off"
            Store.log(this, when (r) {
                TileResult.CHANGED -> "$n switched $w"
                TileResult.ALREADY -> "$n was already $w"
                TileResult.NOT_FOUND -> "$n tile not found in Quick Settings — add it to the panel"
                TileResult.FAILED -> "$n didn't switch $w"
            })
        }
    }

    private fun names(keys: List<String>) = keys.joinToString(", ") { Tiles.byKey(it).name }

    private fun isInteractive() = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
    private fun isLocked() = (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    // ---- cover overlay so the panel flash isn't seen ----------------------

    private fun showCover(text: String) {
        if (overlay != null) return
        runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
            val pill = TextView(this).apply {
                this.text = "Shortcut · $text"
                setTextColor(Color.parseColor("#F4F1EA"))
                textSize = 15f
                setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(24f).toFloat(); setColor(Color.parseColor("#2A2D34"))
                }
            }
            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor("#F216181D"))
                addView(pill, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            )
            if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            wm.addView(root, lp)
            overlay = root
            // Safety net: never leave the cover up.
            root.postDelayed({ removeCover() }, 6000)
        }
    }

    private fun removeCover() {
        val v = overlay ?: return
        overlay = null
        runCatching { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) }
    }
}
