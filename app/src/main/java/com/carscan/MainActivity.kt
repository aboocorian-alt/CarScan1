package com.carscan

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        if (Build.VERSION.SDK_INT >= 31) requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { Screen(this) }
                }
            }
        }
    }
}

private fun sevStyle(c: Char) = when (c) {
    'c' -> "حرجة" to Color(0xFFDC2626); 'h' -> "عالية" to Color(0xFFEA580C)
    'm' -> "متوسطة" to Color(0xFFCA8A04); else -> "منخفضة" to Color(0xFF16A34A)
}

@SuppressLint("MissingPermission")
@Composable
fun Screen(ctx: Context) {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf("غير متصل") }
    var obd by remember { mutableStateOf<Obd?>(null) }
    var codes by remember { mutableStateOf<List<String>?>(null) }
    var live by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pick by remember { mutableStateOf<List<BluetoothDevice>?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun start(link: Link) {
        scope.launch {
            try {
                status = "جاري التهيئة..."
                obd?.close(); job?.cancel()
                val o = Obd(link); o.init(); obd = o; status = "✅ متصل بالسيارة"
                job = launch { while (isActive) { try { live = o.live() } catch (_: Exception) {}; delay(1500) } }
            } catch (e: Exception) { status = "فشل: ${e.message}"; link.close() }
        }
    }

    fun connect() {
        scope.launch {
            try {
                status = "جاري الاتصال..."
                when (mode) {
                    0 -> start(Links.usb(ctx))
                    1 -> { val l = Links.paired(ctx); if (l.isEmpty()) status = "لا توجد أجهزة مقترنة. اعمل Pair من إعدادات البلوتوث" else pick = l }
                    else -> start(Links.wifi())
                }
            } catch (e: Exception) { status = "فشل الاتصال: ${e.message}" }
        }
    }

    pick?.let { devs ->
        AlertDialog(onDismissRequest = { pick = null }, confirmButton = {}, title = { Text("اختر جهاز OBD") }, text = {
            Column { devs.forEach { d ->
                TextButton(onClick = {
                    pick = null
                    scope.launch { try { start(Links.bt(d)) } catch (e: Exception) { status = "فشل الاتصال: ${e.message}" } }
                }) { Text(d.name ?: d.address) }
            } }
        })
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).statusBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("🚗 فاحص أعطال السيارة", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("USB", "بلوتوث", "WiFi").forEachIndexed { i, t ->
                if (mode == i) Button(onClick = { mode = i }, Modifier.weight(1f)) { Text(t) }
                else OutlinedButton(onClick = { mode = i }, Modifier.weight(1f)) { Text(t) }
            }
        }
        Button(onClick = { connect() }, Modifier.fillMaxWidth()) { Text("🔌 اتصال") }
        Text(status)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = obd != null, modifier = Modifier.weight(1f), onClick = {
                scope.launch { try { status = "جاري الفحص..."; codes = obd!!.dtcs(); status = "✅ تم الفحص" } catch (e: Exception) { status = "فشل الفحص: ${e.message}" } }
            }) { Text("🔍 فحص الأعطال") }
            OutlinedButton(enabled = obd != null, modifier = Modifier.weight(1f), onClick = {
                scope.launch { try { obd!!.clear(); codes = emptyList(); status = "تم مسح الأكواد" } catch (e: Exception) { status = "فشل المسح" } }
            }) { Text("🧹 مسح الأكواد") }
        }
        if (live.isNotEmpty()) Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                live.entries.chunked(2).forEach { row ->
                    Row(Modifier.fillMaxWidth()) { row.forEach { (k, v) ->
                        Column(Modifier.weight(1f)) { Text(v, fontSize = 20.sp, fontWeight = FontWeight.Bold); Text(k, fontSize = 12.sp) }
                    } }
                }
            }
        }
        codes?.let { cs ->
            if (cs.isEmpty()) Text("✅ لا توجد أعطال مخزّنة")
            cs.forEach { c ->
                val e = DtcDb.explain(c); val (n, col) = sevStyle(e.sev)
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("$c — ${e.desc}", fontWeight = FontWeight.Bold)
                        Text("الخطورة: $n", color = col, fontWeight = FontWeight.Bold)
                        Text("النظام: ${e.sys}")
                        Text("📍 المكان المحتمل: ${e.loc}")
                    }
                }
            }
        }
    }
}
