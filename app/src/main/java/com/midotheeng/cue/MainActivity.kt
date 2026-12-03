package com.midotheeng.cue

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// ---------- Look ----------

internal val Ink = Color(0xFF16181D)
internal val InkSoft = Color(0xFF2A2D34)
internal val Paper = Color(0xFFF4F1EA)
internal val Card = Color(0xFFFFFFFF)
internal val Ember = Color(0xFFE8553A)
internal val Muted = Color(0xFF6E6A63)
internal val Good = Color(0xFF2E7D5B)

private val scheme = lightColorScheme(
    primary = Ink, onPrimary = Paper, secondary = Ember, onSecondary = Color.White,
    background = Paper, surface = Card, onSurface = Ink, onBackground = Ink,
    surfaceVariant = Color(0xFFEAE5DA), outline = Color(0xFFD5CFC3),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Store.load(this)
        Daily.load(this)
        Daily.schedule(this)
        setContent { MaterialTheme(colorScheme = scheme) { App() } }
    }
}

// ---------- Helpers ----------

data class AppInfo(val pkg: String, val label: String, val icon: Bitmap?)

private fun a11yOn(ctx: Context): Boolean {
    val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
    return list.contains("${ctx.packageName}/", ignoreCase = true)
}

private fun notifOn(ctx: Context) =
    NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

private fun open(ctx: Context, action: String, data: Uri? = null) {
    runCatching { ctx.startActivity(Intent(action, data).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { Toast.makeText(ctx, "Couldn't open settings", Toast.LENGTH_SHORT).show() }
}

private suspend fun loadApps(ctx: Context): List<AppInfo> = withContext(Dispatchers.IO) {
    val pm = ctx.packageManager
    val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    pm.queryIntentActivities(i, 0)
        .distinctBy { it.activityInfo.packageName }
        .filter { it.activityInfo.packageName != ctx.packageName }
        .map {
            AppInfo(
                it.activityInfo.packageName,
                it.loadLabel(pm).toString(),
                runCatching { it.loadIcon(pm).toBitmap(96, 96) }.getOrNull(),
            )
        }
        .sortedBy { it.label.lowercase() }
}

private fun appIcon(ctx: Context, pkg: String): Bitmap? =
    runCatching { ctx.packageManager.getApplicationIcon(pkg).toBitmap(96, 96) }.getOrNull()

private fun summary(s: Shortcut): String {
    val tiles = s.tiles.joinToString(" + ") { Tiles.byKey(it).name }
    val ends = buildList {
        if (s.offOnNotification) add("after its notification")
        if (s.offOnLeave) add("when it closes")
        if (s.timeoutSec > 0) add("after ${fmtTime(s.timeoutSec)}")
    }
    return if (ends.isEmpty()) "$tiles on while open" else "$tiles on, off ${ends.joinToString(" or ")}"
}

private fun fmtTime(sec: Int) = if (sec < 60) "${sec}s" else "${sec / 60} min"

// ---------- App ----------

@Composable
fun App() {
    var editing by remember { mutableStateOf<Shortcut?>(null) }
    var isNew by remember { mutableStateOf(false) }
    var verse by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize(), color = Paper) {
        val e = editing
        if (verse) {
            VerseScreen(onClose = { verse = false })
        } else if (e == null) {
            Home(
                onVerse = { verse = true },
                onEdit = { editing = it; isNew = false },
                onAdd = { editing = Shortcut(appPackage = "", appLabel = "", tiles = listOf(Tiles.NFC.key)); isNew = true },
            )
        } else {
            Editor(e, isNew, onClose = { editing = null })
        }
    }
}

@Composable
private fun Home(onVerse: () -> Unit, onEdit: (Shortcut) -> Unit, onAdd: () -> Unit) {
    val ctx = LocalContext.current
    var a11y by remember { mutableStateOf(a11yOn(ctx)) }
    var notif by remember { mutableStateOf(notifOn(ctx)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { a11y = a11yOn(ctx); notif = notifOn(ctx) }
    val running by CueService.running.collectAsStateWithLifecycle()
    val shortcuts by Store.shortcuts.collectAsStateWithLifecycle()
    val log by Store.log.collectAsStateWithLifecycle()
    val cover by Store.cover.collectAsStateWithLifecycle()
    var showLog by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().statusBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text("Shortcut", fontSize = 40.sp, fontWeight = FontWeight.Black, color = Ink)
                    Box(Modifier.padding(start = 4.dp, bottom = 12.dp).size(9.dp).clip(CircleShape).background(Ember))
                }
                Text("Things your phone does by itself.", color = Muted, fontSize = 15.sp)
                Spacer(Modifier.height(8.dp))
            }

            if (!a11y || !running || !notif) item {
                SetupCard(a11y && running, notif)
            }

            item { ShortcutBoard(shortcuts, onVerse, onEdit, onAdd) }

            item { Spacer(Modifier.height(8.dp)); SectionLabel("Settings") }
            item {
                CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Hide the panel while switching", fontWeight = FontWeight.SemiBold)
                            Text("Covers the screen for a moment so you don't see Quick Settings flash.",
                                color = Muted, fontSize = 13.sp)
                        }
                        Switch(cover, { Store.setCover(ctx, it) })
                    }
                }
            }
            item {
                CardBox(Modifier.clickable { showLog = !showLog }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Activity", fontWeight = FontWeight.SemiBold)
                            Text(log.firstOrNull() ?: "Nothing yet", color = Muted, fontSize = 13.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(if (showLog) "Hide" else "Show", color = Ember, fontWeight = FontWeight.SemiBold)
                    }
                    if (showLog) {
                        Spacer(Modifier.height(10.dp))
                        log.take(40).forEach {
                            Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = InkSoft,
                                modifier = Modifier.padding(vertical = 2.dp))
                        }
                        if (log.isNotEmpty()) TextButton(onClick = { Store.clearLog(ctx) }) { Text("Clear", color = Muted) }
                    }
                }
            }
            item {
                Text(
                    "Tip: set the power-button double-tap to open Google Wallet. Shortcut sees Wallet open, turns NFC on, " +
                        "and turns it off once the payment notification arrives or you leave Wallet.",
                    color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp),
                )
            }
        }

    }
}

@Composable
private fun SetupCard(a11y: Boolean, notif: Boolean) {
    val ctx = LocalContext.current
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Ink).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Two switches to set up", color = Paper, fontWeight = FontWeight.Bold, fontSize = 17.sp)
        SetupStep(1, "Accessibility", "Lets Shortcut see which app is open and tap Quick Settings tiles.", a11y) {
            open(ctx, Settings.ACTION_ACCESSIBILITY_SETTINGS)
        }
        SetupStep(2, "Notification access", "Lets Shortcut notice Wallet's payment notification.", notif) {
            open(ctx, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
        if (!a11y) {
            Text(
                "If Android says “Restricted setting”: open App info, tap ⋮ at the top, choose “Allow restricted settings”, then try again.",
                color = Paper.copy(alpha = 0.7f), fontSize = 12.sp,
            )
            Text("Open App info", color = Ember, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                modifier = Modifier.clickable {
                    open(ctx, Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                })
        }
    }
}

@Composable
private fun SetupStep(n: Int, title: String, body: String, done: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(InkSoft)
            .clickable(enabled = !done, onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(28.dp).clip(CircleShape).background(if (done) Good else Ember),
            contentAlignment = Alignment.Center,
        ) {
            if (done) Icon(Icons.Default.Check, null, tint = Color.White, modifier = Modifier.size(16.dp))
            else Text("$n", color = Color.White, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, color = Paper, fontWeight = FontWeight.SemiBold)
            Text(body, color = Paper.copy(alpha = 0.7f), fontSize = 12.sp)
        }
        if (!done) Text("Turn on", color = Ember, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
    }
}

@Composable
internal fun SectionLabel(t: String) =
    Text(t.uppercase(), color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)

@Composable
internal fun CardBox(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Card).then(modifier).padding(16.dp),
        content = content,
    )
}

@Composable
private fun AppIcon(bmp: Bitmap?, size: Int = 44) {
    if (bmp != null) Image(bmp.asImageBitmap(), null, Modifier.size(size.dp).clip(RoundedCornerShape(12.dp)))
    else Box(Modifier.size(size.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFFEAE5DA)))
}

/** The big rectangle holding every shortcut as a small square, with a "+" square at the end. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShortcutBoard(shortcuts: List<Shortcut>, onVerse: () -> Unit, onEdit: (Shortcut) -> Unit, onAdd: () -> Unit) {
    val ctx = LocalContext.current
    val cols = 3
    // The Wallet shortcut always sits first.
    val ordered = shortcuts.sortedBy { if (it.appPackage == WALLET_PKG) 0 else 1 }
    val daily by Daily.cfg.collectAsStateWithLifecycle()
    // Wallet first, then the daily verse, then the rest, then "+".
    val wallet = ordered.takeWhile { it.appPackage == WALLET_PKG }
    val cells: List<Any?> = wallet + (if (daily.added) listOf("verse") else emptyList()) + ordered.drop(wallet.size) + listOf(null)
    var choosing by remember { mutableStateOf(false) }
    val addClick: () -> Unit = {
        if (daily.added) onAdd()
        else { choosing = true }
    }
    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text("New shortcut") },
        text = { Text("What do you want to add?") },
        confirmButton = { TextButton(onClick = { choosing = false; onAdd() }) { Text("App shortcut") } },
        dismissButton = {
            TextButton(onClick = { choosing = false; Daily.save(ctx, daily.copy(added = true)); onVerse() }) { Text("بيت اليوم") }
        },
    )
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Ink).padding(14.dp),
    ) {
        Row(Modifier.padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("My shortcuts", color = Paper, fontWeight = FontWeight.Bold, fontSize = 17.sp, modifier = Modifier.weight(1f))
            Text("${shortcuts.count { it.enabled } + (if (daily.enabled) 1 else 0)} on", color = Paper.copy(alpha = 0.55f), fontSize = 13.sp)
        }
        cells.chunked(cols).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { sc ->
                    Box(Modifier.weight(1f).aspectRatio(1f)) {
                        when (sc) {
                            null -> AddSquare(addClick)
                            "verse" -> VerseSquare(daily, onVerse)
                            is Shortcut -> ShortcutSquare(sc, onClick = { onEdit(sc) })
                            else -> {}
                        }
                    }
                }
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        Text("Tap to edit · hold to switch on/off", color = Paper.copy(alpha = 0.45f), fontSize = 11.sp,
            modifier = Modifier.padding(start = 6.dp, bottom = 2.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShortcutSquare(s: Shortcut, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val icon = remember(s.appPackage) { appIcon(ctx, s.appPackage) }
    val bg = if (s.enabled) Paper else InkSoft
    val fg = if (s.enabled) Ink else Paper.copy(alpha = 0.6f)
    Column(
        Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp)).background(bg)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    Store.upsert(ctx, s.copy(enabled = !s.enabled))
                    Toast.makeText(ctx, "${shortName(s)} ${if (s.enabled) "off" else "on"}", Toast.LENGTH_SHORT).show()
                },
            )
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(Modifier.alpha(if (s.enabled) 1f else 0.5f)) { AppIcon(icon, 30) }
            Spacer(Modifier.weight(1f))
            RemoveX(shortName(s), dark = s.enabled) { Store.delete(ctx, s.id) }
        }
        Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(shortName(s), color = fg, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Box(Modifier.padding(start = 5.dp).size(7.dp).clip(CircleShape).background(if (s.enabled) Ember else Paper.copy(alpha = 0.25f)))
        }
        Text(s.tiles.joinToString(" + ") { Tiles.byKey(it).name }, color = fg.copy(alpha = 0.6f), fontSize = 11.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AddSquare(onClick: () -> Unit) {
    Box(
        Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp))
            .border(1.5.dp, Paper.copy(alpha = 0.25f), RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Add, "New shortcut", tint = Paper, modifier = Modifier.size(28.dp))
            Text("New", color = Paper.copy(alpha = 0.7f), fontSize = 12.sp)
        }
    }
}

/** Small × in a square's corner; asks once, then removes. */
@Composable
internal fun RemoveX(name: String, dark: Boolean, onRemove: () -> Unit) {
    var ask by remember { mutableStateOf(false) }
    Box(
        Modifier.size(24.dp).clip(CircleShape)
            .background(if (dark) Ink.copy(alpha = 0.08f) else Paper.copy(alpha = 0.15f))
            .clickable { ask = true },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.Close, "Remove", tint = if (dark) Ink.copy(alpha = 0.6f) else Paper.copy(alpha = 0.7f),
            modifier = Modifier.size(14.dp))
    }
    if (ask) AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text("Remove $name?") },
        confirmButton = { TextButton(onClick = { ask = false; onRemove() }) { Text("Remove", color = Ember) } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("Cancel") } },
    )
}

private fun shortName(s: Shortcut) = s.appLabel.removePrefix("Google ").ifBlank { s.appLabel }

// ---------- Editor ----------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Editor(start: Shortcut, isNew: Boolean, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var s by remember { mutableStateOf(start) }
    var picking by remember { mutableStateOf(isNew) }
    var custom by remember { mutableStateOf("") }
    val running by CueService.running.collectAsStateWithLifecycle()
    val icon = remember(s.appPackage) { if (s.appPackage.isBlank()) null else appIcon(ctx, s.appPackage) }
    BackHandler(onBack = onClose)

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Default.ArrowBack, "Back") }
            Text(if (isNew) "New shortcut" else "Edit shortcut", fontSize = 20.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            if (!isNew) TextButton(onClick = { Store.delete(ctx, s.id); onClose() }) { Text("Delete", color = Ember) }
        }

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionLabel("When this app opens")
            CardBox(Modifier.clickable { picking = true }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(icon)
                    Text(if (s.appLabel.isBlank()) "Pick an app" else s.appLabel,
                        fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
                        modifier = Modifier.weight(1f).padding(horizontal = 14.dp))
                    Text("Change", color = Ember, fontWeight = FontWeight.SemiBold)
                }
            }

            SectionLabel("Turn on")
            CardBox {
                val all = Tiles.BUILT_IN + s.tiles.filter { it.startsWith("custom:") }.map { Tiles.byKey(it) }
                val checkIcon: @Composable () -> Unit = { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    all.forEach { t ->
                        val on = t.key in s.tiles
                        FilterChip(
                            selected = on,
                            onClick = { s = s.copy(tiles = if (on) s.tiles - t.key else s.tiles + t.key) },
                            label = { Text(t.name) },
                            leadingIcon = if (on) checkIcon else null,
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Ink, selectedLabelColor = Paper, selectedLeadingIconColor = Paper),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        custom, { custom = it }, Modifier.weight(1f), singleLine = true,
                        placeholder = { Text("Other tile, by its name") },
                    )
                    TextButton(
                        enabled = custom.isNotBlank(),
                        onClick = {
                            val k = Tiles.custom(custom.trim()).key
                            if (k !in s.tiles) s = s.copy(tiles = s.tiles + k)
                            custom = ""
                        },
                    ) { Text("Add") }
                }
                Text("Shortcut taps these in your Quick Settings panel, so each one has to be in the panel.",
                    color = Muted, fontSize = 12.sp)
            }

            SectionLabel("Turn them off")
            CardBox {
                ToggleRow("After the app's notification",
                    "For Wallet this is the “payment sent” notification.", s.offOnNotification) {
                    s = s.copy(offOnNotification = it)
                }
                if (s.offOnNotification) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, bottom = 6.dp)) {
                        Text("Wait", color = Muted, fontSize = 14.sp)
                        listOf(0, 2, 5, 10).forEach { d ->
                            Choice("${d}s", s.notifDelaySec == d) { s = s.copy(notifDelaySec = d) }
                        }
                    }
                }
                HorizontalDivider(color = Color(0xFFEFEAE0))
                ToggleRow("When I leave the app", "Going home, switching apps, or locking the screen.", s.offOnLeave) {
                    s = s.copy(offOnLeave = it)
                }
                HorizontalDivider(color = Color(0xFFEFEAE0))
                Column(Modifier.padding(vertical = 10.dp)) {
                    Text("Time limit", fontWeight = FontWeight.SemiBold)
                    Text("Off after this long, no matter what.", color = Muted, fontSize = 13.sp)
                    Row(Modifier.padding(top = 6.dp)) {
                        listOf(0 to "None", 60 to "1 min", 120 to "2 min", 300 to "5 min", 600 to "10 min").forEach { (v, l) ->
                            Choice(l, s.timeoutSec == v) { s = s.copy(timeoutSec = v) }
                        }
                    }
                }
                HorizontalDivider(color = Color(0xFFEFEAE0))
                ToggleRow("Leave it on if it was already on",
                    "Only switch off what Shortcut switched on.", s.onlyOffIfCueTurnedOn) {
                    s = s.copy(onlyOffIfCueTurnedOn = it)
                }
            }

            if (s.tiles.isNotEmpty()) {
                SectionLabel("Try it")
                CardBox {
                    Text(
                        if (running) "Flips a tile and back, so you can see Shortcut can reach it."
                        else "Turn on Shortcut in Accessibility first.",
                        color = Muted, fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        s.tiles.forEach { k ->
                            OutlinedButton(enabled = running, onClick = {
                                CueService.instance?.test(k)
                                Toast.makeText(ctx, "Testing ${Tiles.byKey(k).name}, see Activity", Toast.LENGTH_SHORT).show()
                            }) { Text("Test ${Tiles.byKey(k).name}") }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        Button(
            onClick = {
                Store.upsert(ctx, s.copy(enabled = if (isNew) true else s.enabled)); onClose()
            },
            enabled = s.appPackage.isNotBlank() && s.tiles.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(20.dp).height(54.dp),
            shape = RoundedCornerShape(16.dp),
        ) { Text("Save", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
    }

    if (picking) AppPicker(
        onPick = { a -> s = s.copy(appPackage = a.pkg, appLabel = a.label); picking = false },
        onDismiss = { picking = false },
    )
}

@Composable
internal fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.padding(start = 6.dp).clip(RoundedCornerShape(10.dp))
            .background(if (selected) Ink else Color(0xFFEFEAE0)).clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) { Text(label, color = if (selected) Paper else Ink, fontSize = 13.sp) }
}

@Composable
internal fun ToggleRow(title: String, body: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(body, color = Muted, fontSize = 13.sp)
        }
        Switch(value, onChange)
    }
}

@Composable
private fun AppPicker(onPick: (AppInfo) -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var apps by remember { mutableStateOf<List<AppInfo>?>(null) }
    var q by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { apps = loadApps(ctx) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().fillMaxHeight(0.85f).clip(RoundedCornerShape(24.dp)).background(Paper).padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Pick an app", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Close") }
            }
            OutlinedTextField(
                q, { q = it }, Modifier.fillMaxWidth(), singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, null) }, placeholder = { Text("Search") },
            )
            Spacer(Modifier.height(8.dp))
            val list = apps
            if (list == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Ink) }
            } else {
                val shown = list.filter { q.isBlank() || it.label.contains(q, true) || it.pkg.contains(q, true) }
                LazyColumn {
                    items(shown, key = { it.pkg }) { a ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onPick(a) }
                                .padding(vertical = 8.dp, horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppIcon(a.icon, 36)
                            Text(a.label, Modifier.padding(start = 12.dp), fontSize = 15.sp)
                        }
                    }
                }
            }
        }
    }
}
