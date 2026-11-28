package com.midotheeng.cue

import android.accessibilityservice.AccessibilityService
import android.nfc.NfcAdapter
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay

enum class TileResult { CHANGED, ALREADY, NOT_FOUND, FAILED }

/**
 * Switches Quick Settings tiles the way you would by hand: pull the panel down,
 * find the tile by its name, tap it, check it worked, close the panel.
 */
class QsToggler(private val svc: AccessibilityService) {

    private val systemUi = "com.android.systemui"
    var lastDump: String? = null

    private fun nfcState(): Boolean? =
        runCatching { NfcAdapter.getDefaultAdapter(svc)?.isEnabled }.getOrNull()

    /** Current state without opening the panel, when Android lets us read it. */
    fun knownState(tile: Tile): Boolean? = if (tile.key == Tiles.NFC.key) nfcState() else null

    suspend fun apply(targets: List<Pair<Tile, Boolean>>): Map<String, TileResult> {
        val results = mutableMapOf<String, TileResult>()
        val todo = targets.filter { (tile, want) ->
            val now = knownState(tile)
            if (now != null && now == want) { results[tile.key] = TileResult.ALREADY; false } else true
        }
        if (todo.isEmpty()) return results

        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
        try {
            lastDump = null
            if (!waitForPanel()) {
                lastDump = dumpLabels()
                todo.forEach { results[it.first.key] = TileResult.NOT_FOUND }
                return results
            }
            delay(250) // let the expand animation settle so tiles are laid out
            var pagesScrolled = 0
            for ((tile, want) in todo) {
                var node = findTile(tile)
                var tries = 0
                while (node == null && tries < 4) {
                    if (!scrollPanel()) break
                    pagesScrolled++
                    tries++
                    delay(400)
                    node = findTile(tile)
                }
                if (node == null) {
                    results[tile.key] = TileResult.NOT_FOUND
                    lastDump = dumpLabels()
                    continue
                }

                val before = knownState(tile) ?: readState(node)
                if (before != null && before == want) { results[tile.key] = TileResult.ALREADY; continue }

                val target = clickable(node)
                if (target == null || !target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    results[tile.key] = TileResult.FAILED; continue
                }
                results[tile.key] = if (verify(tile, want)) TileResult.CHANGED else TileResult.FAILED
            }
            repeat(pagesScrolled) { scrollPanel(back = true); delay(150) }
        } finally {
            closePanel()
        }
        return results
    }

    private suspend fun waitForPanel(): Boolean {
        repeat(20) {
            if (systemUiRoots().isNotEmpty() && Tiles.BUILT_IN.any { t -> findTile(t) != null }) return true
            delay(100)
        }
        return systemUiRoots().isNotEmpty()
    }

    private suspend fun verify(tile: Tile, want: Boolean): Boolean {
        repeat(15) {
            delay(150)
            val s = knownState(tile) ?: findTile(tile)?.let { readState(it) }
            if (s == want) return true
        }
        // Tiles that don't report their state: trust the tap went through.
        return knownState(tile) == null && findTile(tile)?.let { readState(it) } == null
    }

    fun closePanel() {
        if (Build.VERSION.SDK_INT >= 31) {
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        } else {
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }

    private fun systemUiRoots(): List<AccessibilityNodeInfo> {
        val roots = runCatching { svc.windows.mapNotNull { it.root } }.getOrDefault(emptyList())
            .filter { it.packageName?.toString() == systemUi }
        if (roots.isNotEmpty()) return roots
        return listOfNotNull(svc.rootInActiveWindow?.takeIf { it.packageName?.toString() == systemUi })
    }

    private fun norm(s: CharSequence?): String =
        s?.toString()?.replace('‑', '-')?.replace(' ', ' ')?.trim()?.lowercase() ?: ""

    private fun matches(node: AccessibilityNodeInfo, tile: Tile): Boolean {
        val texts = listOf(norm(node.text), norm(node.contentDescription))
        return tile.labels.any { l ->
            val label = norm(l)
            texts.any { t -> t == label || t.startsWith("$label,") || t.startsWith("$label ") || t.startsWith("$label.") }
        }
    }

    fun findTile(tile: Tile): AccessibilityNodeInfo? {
        var fallback: AccessibilityNodeInfo? = null
        for (root in systemUiRoots()) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            while (queue.isNotEmpty() && seen < 3000) {
                val n = queue.removeFirst(); seen++
                if (matches(n, tile)) {
                    if (n.isVisibleToUser) return n
                    if (fallback == null) fallback = n
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return fallback
    }

    /** true = on, false = off, null = the tile doesn't say. */
    fun readState(node: AccessibilityNodeInfo): Boolean? {
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        var p: AccessibilityNodeInfo? = node
        var depth = 0
        while (p != null && depth < 4) { candidates.add(p); p = p.parent; depth++ }
        for (i in 0 until node.childCount) node.getChild(i)?.let { candidates.add(it) }

        for (c in candidates) if (c.isCheckable) return c.isChecked
        for (c in candidates) {
            val parts = mutableListOf(norm(c.contentDescription), norm(c.text))
            if (Build.VERSION.SDK_INT >= 30) parts.add(0, norm(c.stateDescription))
            for (s in parts) {
                if (s.isEmpty()) continue
                if (s == "on" || s.endsWith(", on") || s.endsWith(" on") || s.contains("turned on")) return true
                if (s == "off" || s.endsWith(", off") || s.endsWith(" off") || s.contains("turned off")) return false
            }
        }
        return null
    }

    fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var p: AccessibilityNodeInfo? = node
        var depth = 0
        while (p != null && depth < 6) {
            if (p.isClickable) return p
            p = p.parent; depth++
        }
        return null
    }

    /** What the panel shows, for the Activity log when a tile can't be found. */
    fun dumpLabels(): String {
        val out = linkedSetOf<String>()
        for (root in systemUiRoots()) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            while (queue.isNotEmpty() && seen < 3000 && out.size < 25) {
                val n = queue.removeFirst(); seen++
                val t = (n.contentDescription ?: n.text)?.toString()?.trim()
                if (!t.isNullOrEmpty() && n.isVisibleToUser) out.add(t.take(30))
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return if (out.isEmpty()) "(panel not readable)" else out.joinToString(" | ")
    }

    private fun scrollPanel(back: Boolean = false): Boolean {
        val action = if (back) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        for (root in systemUiRoots()) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            while (queue.isNotEmpty() && seen < 3000) {
                val n = queue.removeFirst(); seen++
                if (n.isScrollable && n.isVisibleToUser && n.performAction(action)) return true
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }
}
