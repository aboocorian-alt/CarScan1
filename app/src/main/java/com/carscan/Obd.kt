package com.carscan

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.*
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlin.coroutines.resume

abstract class Link {
    private val lock = Mutex()
    abstract fun write(b: ByteArray)
    abstract fun read(buf: ByteArray, ms: Int): Int
    abstract fun close()

    suspend fun send(cmd: String, timeout: Long = 6000): String = lock.withLock {
        withContext(Dispatchers.IO) {
            write((cmd + "\r").toByteArray())
            val sb = StringBuilder(); val buf = ByteArray(256)
            val end = System.currentTimeMillis() + timeout
            while (System.currentTimeMillis() < end) {
                val n = read(buf, 100)
                if (n > 0) { sb.append(String(buf, 0, n)); if (sb.contains(">")) break }
            }
            sb.toString()
        }
    }
}

class StreamLink(private val i: InputStream, private val o: OutputStream, private val c: Closeable) : Link() {
    override fun write(b: ByteArray) { o.write(b); o.flush() }
    override fun read(buf: ByteArray, ms: Int): Int =
        if (i.available() > 0) i.read(buf) else { Thread.sleep(20); 0 }
    override fun close() { try { c.close() } catch (_: Exception) {} }
}

class UsbLink(private val p: UsbSerialPort) : Link() {
    override fun write(b: ByteArray) = p.write(b, 2000)
    override fun read(buf: ByteArray, ms: Int): Int = p.read(buf, ms)
    override fun close() { try { p.close() } catch (_: Exception) {} }
    fun baud(b: Int) = p.setParameters(b, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
}

object Links {
    suspend fun wifi(): Link = withContext(Dispatchers.IO) {
        val s = Socket(); s.connect(InetSocketAddress("192.168.0.10", 35000), 5000)
        StreamLink(s.getInputStream(), s.getOutputStream(), s)
    }

    @SuppressLint("MissingPermission")
    fun paired(ctx: Context): List<BluetoothDevice> =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bondedDevices?.toList() ?: emptyList()

    @SuppressLint("MissingPermission")
    suspend fun bt(d: BluetoothDevice): Link = withContext(Dispatchers.IO) {
        val s = d.createRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"))
        s.connect()
        StreamLink(s.inputStream, s.outputStream, s)
    }

    private suspend fun askUsb(ctx: Context, m: UsbManager, d: UsbDevice) {
        val act = "com.carscan.USB"
        suspendCancellableCoroutine<Unit> { c ->
            val r = object : BroadcastReceiver() {
                override fun onReceive(x: Context, i: Intent) { ctx.unregisterReceiver(this); if (c.isActive) c.resume(Unit) }
            }
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, IntentFilter(act), Context.RECEIVER_NOT_EXPORTED)
            else ctx.registerReceiver(r, IntentFilter(act))
            val fl = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            m.requestPermission(d, PendingIntent.getBroadcast(ctx, 0, Intent(act).setPackage(ctx.packageName), fl))
        }
    }

    suspend fun usb(ctx: Context): Link = withContext(Dispatchers.IO) {
        val m = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val drv = UsbSerialProber.getDefaultProber().findAllDrivers(m).firstOrNull()
            ?: throw Exception("لم أجد جهاز USB. تأكد من كابل OTG ووصل الجهاز")
        if (!m.hasPermission(drv.device)) askUsb(ctx, m, drv.device)
        val conn = m.openDevice(drv.device) ?: throw Exception("لم يتم منح إذن USB")
        val port = drv.ports[0]; port.open(conn)
        val link = UsbLink(port)
        for (b in listOf(38400, 115200, 9600)) {
            link.baud(b)
            if (link.send("ATZ", 3000).contains("ELM", true)) return@withContext link
        }
        link.close(); throw Exception("الجهاز لا يرد. جرّب كابلاً أو جهازاً آخر")
    }
}

class Obd(private val l: Link) {
    suspend fun init() {
        for (c in listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) l.send(c, 4000)
        val r = l.send("0100", 12000)
        if (r.contains("UNABLE", true) || r.contains("ERROR", true)) throw Exception("السيارة لا ترد. شغّل الكونتاك")
    }

    private val bad = Regex("NO DATA|UNABLE|ERROR|SEARCH|BUS", RegexOption.IGNORE_CASE)
    private fun hex(r: String): List<Int> = r.split(Regex("[\\r\\n]+"))
        .map { it.replace(">", "").trim() }.filter { it.isNotEmpty() && !bad.containsMatchIn(it) }
        .flatMap { line ->
            val t = line.replace(Regex("^\\d:\\s*"), "")
            if (Regex("^[0-9A-Fa-f]{3}$").matches(t)) emptyList()
            else t.split(Regex("\\s+")).filter { Regex("^[0-9A-Fa-f]{2}$").matches(it) }.map { it.toInt(16) }
        }

    private fun dec(a: Int, b: Int) =
        "PCBU"[a shr 6].toString() + ((a shr 4) and 3) + (a and 15).toString(16).uppercase() + "%02X".format(b)

    suspend fun dtcs(): List<String> {
        val h = hex(l.send("03", 10000))
        val i = h.indexOf(0x43); if (i < 0) return emptyList()
        var d = h.drop(i + 1); if (d.size % 2 == 1) d = d.drop(1)
        return d.chunked(2).filter { it.size == 2 && (it[0] != 0 || it[1] != 0) }.map { dec(it[0], it[1]) }
    }

    suspend fun clear() { l.send("04", 6000) }

    private suspend fun pid(p: Int, n: Int): List<Int>? {
        val h = hex(l.send("01%02X".format(p), 3000))
        val i = h.indices.firstOrNull { h[it] == 0x41 && h.getOrNull(it + 1) == p } ?: return null
        return h.drop(i + 2).take(n).takeIf { it.size == n }
    }

    private fun f(a: List<Int>?, g: (List<Int>) -> Double) = a?.let { "%.0f".format(g(it)) } ?: "—"

    suspend fun live(): Map<String, String> = linkedMapOf(
        "لفات المحرك (rpm)" to f(pid(0x0C, 2)) { (it[0] * 256 + it[1]) / 4.0 },
        "السرعة (كم/س)" to f(pid(0x0D, 1)) { it[0].toDouble() },
        "حرارة المحرك (°م)" to f(pid(0x05, 1)) { it[0] - 40.0 },
        "الخانق (%)" to f(pid(0x11, 1)) { it[0] * 100 / 255.0 },
        "حمل المحرك (%)" to f(pid(0x04, 1)) { it[0] * 100 / 255.0 },
        "الفولت (V)" to (pid(0x42, 2)?.let { "%.1f".format((it[0] * 256 + it[1]) / 1000.0) } ?: "—")
    )

    fun close() = l.close()
}
