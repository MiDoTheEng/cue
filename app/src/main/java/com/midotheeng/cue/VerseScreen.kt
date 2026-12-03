package com.midotheeng.cue

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.ContactsContract
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private fun fmtClock(h: Int, m: Int): String {
    val hh = if (h % 12 == 0) 12 else h % 12
    return "%d:%02d %s".format(hh, m, if (h < 12) "ص" else "م")
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VerseSquare(c: DailyVerse, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val bg = if (c.enabled) Paper else InkSoft
    val fg = if (c.enabled) Ink else Paper.copy(alpha = 0.6f)
    Column(
        Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp)).background(bg)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    if (c.phone.isBlank() && c.instagram.isBlank()) onClick()
                    else {
                        Daily.save(ctx, c.copy(enabled = !c.enabled))
                        Toast.makeText(ctx, "بيت اليوم ${if (c.enabled) "off" else "on"}", Toast.LENGTH_SHORT).show()
                    }
                },
            )
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(Modifier.size(30.dp).clip(RoundedCornerShape(9.dp)).background(Ember), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Favorite, null, tint = Paper, modifier = Modifier.size(17.dp))
            }
            Spacer(Modifier.weight(1f))
            RemoveX("بيت اليوم", dark = c.enabled) { Daily.save(ctx, c.copy(added = false, enabled = false)) }
        }
        Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("بيت اليوم", color = fg, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1)
            Box(Modifier.padding(start = 5.dp).size(7.dp).clip(CircleShape).background(if (c.enabled) Ember else Paper.copy(alpha = 0.25f)))
        }
        Text(
            if (c.name.isBlank()) "غزل كل يوم" else "${c.name} · ${fmtClock(c.hour, c.minute)}",
            color = fg.copy(alpha = 0.6f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun VerseScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val saved by Daily.cfg.collectAsStateWithLifecycle()
    var c by remember { mutableStateOf(saved) }
    val today = remember { Verses.forDay() }
    BackHandler(onBack = onClose)

    val pickContact = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uri = r.data?.data ?: return@rememberLauncherForActivityResult
        runCatching {
            ctx.contentResolver.query(
                uri,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME),
                null, null, null,
            )?.use { cur ->
                if (cur.moveToFirst()) c = c.copy(phone = cur.getString(0) ?: "", name = cur.getString(1) ?: c.name)
            }
        }
    }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun save() {
        if (c.enabled && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        Daily.save(ctx, c)
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Default.ArrowBack, "Back") }
            Text("بيت اليوم", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        }

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Today's verse
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Ink).padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("بيت النهارده", color = Ember, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))
                Text(today.first, color = Paper, fontSize = 19.sp, textAlign = TextAlign.Center, lineHeight = 30.sp)
                Text(today.second, color = Paper, fontSize = 19.sp, textAlign = TextAlign.Center, lineHeight = 30.sp)
                Spacer(Modifier.height(10.dp))
                Text("— ${today.poet}", color = Paper.copy(alpha = 0.6f), fontSize = 13.sp)
            }

            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CardBox {
                        ToggleRow("يتبعت كل يوم", "إشعار كل يوم فيه البيت، تدوس عليه يفتح الشات والبيت مكتوب.", c.enabled) {
                            c = c.copy(enabled = it)
                        }
                        HorizontalDivider(color = androidx.compose.ui.graphics.Color(0xFFEFEAE0))
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("الساعة", fontWeight = FontWeight.SemiBold)
                                Text("ميعاد الإشعار كل يوم", color = Muted, fontSize = 13.sp)
                            }
                            OutlinedButton(onClick = {
                                TimePickerDialog(ctx, { _, h, m -> c = c.copy(hour = h, minute = m) }, c.hour, c.minute, false).show()
                            }) { Text(fmtClock(c.hour, c.minute)) }
                        }
                    }

                    SectionLabel("لمين")
                    CardBox {
                        OutlinedTextField(
                            c.name, { c = c.copy(name = it) }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text("الاسم") },
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                c.phone, { c = c.copy(phone = it) }, Modifier.weight(1f), singleLine = true,
                                label = { Text("رقم الواتساب") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            )
                            TextButton(onClick = {
                                runCatching {
                                    pickContact.launch(
                                        Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)
                                    )
                                }
                            }) { Text("من الأسماء", color = Ember) }
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            c.instagram, { c = c.copy(instagram = it) }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text("يوزر انستجرام (اختياري)") }, placeholder = { Text("@username") },
                        )
                    }

                    SectionLabel("ابعت دلوقتي")
                    CardBox {
                        Text("انستجرام مش بيسمح البيت يتكتب لوحده، فهيتنسخ وانت تلصقه.", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = c.phone.isNotBlank(),
                                onClick = { save(); if (!Daily.sendWhatsApp(ctx, today)) Toast.makeText(ctx, "واتساب مش موجود", Toast.LENGTH_SHORT).show() },
                                modifier = Modifier.weight(1f),
                            ) { Text("واتساب") }
                            OutlinedButton(
                                onClick = { save(); Daily.sendInstagram(ctx, today) },
                                modifier = Modifier.weight(1f),
                            ) { Text("انستجرام") }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }

        Button(
            onClick = { save(); onClose() },
            enabled = !c.enabled || c.phone.isNotBlank() || c.instagram.isNotBlank(),
            modifier = Modifier.fillMaxWidth().padding(20.dp).height(54.dp),
            shape = RoundedCornerShape(16.dp),
        ) { Text("حفظ", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
    }
}
