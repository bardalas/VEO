package com.veo.player

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The house (#521): the household's lights, boiler, gate and air conditioner, switched on the home network the way their
 * own app does - Tuya's LAN protocol, 3.3 (AES-ECB with the device's key, a CRC), 3.4 (a session key agreed on every
 * connection, HMAC-SHA256) and 3.5 (3.4's conversation sealed with AES-GCM, in a frame of its own: an air conditioner's
 * module). Each action is one short connection, one at a time per device (the older switches take a single one),
 * tried twice: a switch sometimes drops the first. The devices and their keys come from the page once (homeSetup, from
 * the household's account) and are kept in a file of the app's own that is never backed up; the page and the player see
 * names and state only. Where each device is, it says itself: the devices announce themselves on UDP 6666/6667, and the
 * newer ones answer on 7000 when asked.
 */
object Tuya {
    /** A device as the household's account knows it: its key and its data points, by their names (`switch_1`). */
    class Device(val id: String, val name: String, val category: String, val key: String,
                 val points: Map<String, Point>, val names: Map<String, String>, val product: String = "")
    class Point(val code: String, val dp: Int, val writable: Boolean, val values: JSONObject)

    /** One thing to switch, as the page and the player show it. [kind]: light, heat (the boiler), ac (an air conditioner),
     *  press (the gate's buttons). An empty [name]: the page and the player call it by its kind ([place] says which). */
    class Tile(val device: String, val dp: Int, val name: String, val place: String, val kind: String,
               /** the boiler and an air conditioner: the target's point and the measured one, in tenths when [scale] is 1
                *  ([nowScale] for the measured one), the target stepped by [step] within [min]..[max] */
               val setDp: Int = 0, val nowDp: Int = 0, val scale: Int = 0, val step: Int = 1, val min: Int = 0, val max: Int = 0,
               val nowScale: Int = scale,
               /** an air conditioner: its mode's point, and the modes it takes (its own words: cold, hot, auto...) */
               val modeDp: Int = 0, val modes: List<String> = emptyList()) {
        fun json(): JSONObject = JSONObject().put("device", device).put("dp", dp).put("name", name).put("place", place).put("kind", kind)
            .apply {
                if (kind == "heat" || kind == "ac") put("setDp", setDp).put("nowDp", nowDp).put("scale", scale).put("nowScale", nowScale)
                    .put("step", step).put("min", min).put("max", max)
                if (kind == "ac") put("modeDp", modeDp).put("modes", JSONArray(modes))
            }
    }

    private const val FILE = "home.json"
    private const val LISTEN_MS = 7_000L
    private val pool = Executors.newFixedThreadPool(4)
    private val locks = ConcurrentHashMap<String, Any>()
    /** what each device said last (its points), and why one did not answer: "far" (not found or not answering), "key" */
    private val heard = ConcurrentHashMap<String, JSONObject>()
    private val failed = ConcurrentHashMap<String, String>()
    @Volatile private var devices: List<Device>? = null
    /** device id -> [address, protocol version], as the devices last announced themselves */
    @Volatile private var where: JSONObject? = null
    @Volatile private var listenedAt = 0L

    // ---------- what the house has ----------

    private fun file(ctx: Context) = File(ctx.noBackupFilesDir, FILE)

    /** Read once; not behind the lock after that, which a listening holds for seconds. */
    private fun load(ctx: Context) { if (devices == null) loadNow(ctx) }

    @Synchronized private fun loadNow(ctx: Context) {
        if (devices != null) return
        val saved = try { JSONObject(file(ctx).readText()) } catch (e: Exception) { JSONObject() }
        devices = parse(saved.optJSONArray("devices") ?: JSONArray())
        where = saved.optJSONObject("where") ?: JSONObject()
    }

    @Synchronized private fun save(ctx: Context, list: JSONArray) {
        try { file(ctx).writeText(JSONObject().put("devices", list).put("where", where ?: JSONObject()).toString()) } catch (e: Exception) {}
    }
    private var raw = JSONArray()

    private fun parse(list: JSONArray): List<Device> {
        raw = list
        val out = ArrayList<Device>()
        for (i in 0 until list.length()) {
            val d = list.optJSONObject(i) ?: continue
            val pts = HashMap<String, Point>()
            val dps = d.optJSONArray("dps") ?: JSONArray()
            for (j in 0 until dps.length()) {
                val p = dps.optJSONObject(j) ?: continue
                val dp = p.optInt("dp", -1)
                if (dp >= 0) pts[p.optString("code")] = Point(p.optString("code"), dp, p.optBoolean("rw"), p.optJSONObject("values") ?: JSONObject())
            }
            val names = HashMap<String, String>()
            d.optJSONObject("names")?.let { n -> n.keys().forEach { names[it] = n.optString(it) } }
            val key = d.optString("key")
            if (key.length == 16) out.add(Device(d.optString("id"), d.optString("name"), d.optString("category"), key, pts, names, d.optString("product")))
        }
        return out
    }

    /** The household's devices, as the account sent them (`{devices: [...]}`). A device that carries `ip` and `version`
     *  (a test, or a device the box cannot hear) is put where it says. */
    fun setup(ctx: Context, json: String) {
        load(ctx)
        val list = try { JSONObject(json).optJSONArray("devices") ?: return } catch (e: Exception) { return }
        synchronized(this) {
            devices = parse(list)
            val w = where ?: JSONObject()
            for (i in 0 until list.length()) {
                val d = list.optJSONObject(i) ?: continue
                val ip = d.optString("ip")
                if (ip.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) && d.optString("version").isNotEmpty())
                    w.put(d.optString("id"), JSONArray().put(ip).put(d.optString("version")))
            }
            where = w
            save(ctx, list)
        }
        heard.clear(); failed.clear()
    }

    /** Forgets the house: the keys go with it. */
    fun forget(ctx: Context) {
        synchronized(this) { devices = emptyList(); where = JSONObject(); raw = JSONArray(); file(ctx).delete() }
        heard.clear(); failed.clear()
    }

    private fun device(ctx: Context, id: String) = run { load(ctx); devices.orEmpty().firstOrNull { it.id == id } }

    private val SWITCH = Regex("""^switch(_led|_\d+)?$""")
    private val PLAIN = Regex("""^(switch|מתג)\s*\d*$""", RegexOption.IGNORE_CASE)
    /** a switch its owner named unused, in the app that set it up */
    private val UNUSED = Regex("""לא בשימוש|not in use|unused""", RegexOption.IGNORE_CASE)

    /**
     * What there is to switch: every switch of a light or a socket (a switch of several is a tile each, by the name its
     * owner gave it), the boiler, and the gate's buttons. A kids profile gets the lights alone.
     */
    fun tiles(ctx: Context, kids: Boolean): List<Tile> {
        load(ctx)
        val lights = ArrayList<Tile>(); val rest = ArrayList<Tile>()
        for (d in devices.orEmpty()) when (d.category) {
            "wk" -> if (!kids) d.points["switch"]?.let { sw ->
                val set = d.points["temp_set"]; val now = d.points["temp_current"]
                val scale = set?.values?.optInt("scale") ?: 0
                rest.add(Tile(d.id, sw.dp, d.name, "", "heat", set?.dp ?: 0, now?.dp ?: 0, scale,
                    set?.values?.optInt("step", 1)?.coerceAtLeast(1) ?: 1, set?.values?.optInt("min") ?: 0, set?.values?.optInt("max") ?: 0,
                    now?.values?.optInt("scale", scale) ?: scale))
            }
            // an air conditioner: on/off, its target, the room's heat and its mode. Called by its kind, its own name under it
            // (a module keeps the name it came with, "WIFI BLE USB", until it is renamed in its app). Its spec may allow
            // far more than any remote does (one says 90°), so the target stops at 30°.
            "kt" -> if (!kids) d.points["switch"]?.let { sw ->
                val set = d.points["temp_set"]; val now = d.points["temp_current"]; val mode = d.points["mode"]
                val scale = set?.values?.optInt("scale") ?: 0
                val cap = 30 * Math.pow(10.0, scale.toDouble()).toInt()
                val modes = mode?.values?.optJSONArray("range")?.let { r -> (0 until r.length()).map { r.optString(it) }.filter { it.isNotEmpty() } }.orEmpty()
                rest.add(Tile(d.id, sw.dp, "", if (d.name == d.product) "" else d.name.trim(), "ac", set?.dp ?: 0, now?.dp ?: 0, scale,
                    set?.values?.optInt("step", 1)?.coerceAtLeast(1) ?: 1, set?.values?.optInt("min") ?: 0,
                    (set?.values?.optInt("max", cap) ?: cap).coerceAtMost(cap), now?.values?.optInt("scale", scale) ?: scale,
                    if (modes.isEmpty()) 0 else mode?.dp ?: 0, modes))
            }
            "kg", "cz", "pc", "dd", "dj", "tdq" -> {
                val press = d.category == "tdq"                     // a relay: the gate's opener, pressed rather than switched
                if (press && kids) continue
                val sw = d.points.values.filter { it.writable && SWITCH.matches(it.code) }.sortedBy { it.dp }
                for (p in sw) {
                    val own = d.names[p.code]?.trim().orEmpty()
                    if (UNUSED.containsMatchIn(own)) continue
                    val num = p.code.substringAfter("switch_", "").toIntOrNull()
                    val named = own.isNotEmpty() && !PLAIN.matches(own) && sw.size > 1
                    val name = if (named) own else if (sw.size > 1 && num != null) "${d.name} $num" else d.name
                    (if (press) rest else lights).add(Tile(d.id, p.dp, name, if (named) d.name else "", if (press) "press" else "light"))
                }
            }
        }
        return lights + rest
    }

    fun tilesJson(ctx: Context, kids: Boolean): String = JSONArray().apply { tiles(ctx, kids).forEach { put(it.json()) } }.toString()

    /** How a device stands, for the page: its points, or why it did not answer. */
    fun stateJson(id: String): String = JSONObject().put("id", id).put("dps", heard[id] ?: JSONObject.NULL)
        .put("error", failed[id] ?: JSONObject.NULL).toString()

    fun points(id: String): JSONObject? = heard[id]
    fun problem(id: String): String? = failed[id]
    fun isOn(t: Tile): Boolean? = heard[t.device]?.opt(t.dp.toString()) as? Boolean
    fun number(id: String, dp: Int): Int? = (heard[id]?.opt(dp.toString()) as? Number)?.toInt()

    // ---------- asking and switching ----------

    /** Asks every device (or those in [ids]) how it stands; [done] is called for each as it answers, on a worker thread. */
    fun refresh(ctx: Context, ids: Collection<String>? = null, done: (String) -> Unit) {
        load(ctx)
        val list = devices.orEmpty().filter { ids == null || it.id in ids }
            .filter { it.category in setOf("wk", "kt", "kg", "cz", "pc", "dd", "dj", "tdq") }
        for (d in list) pool.execute {
            withDevice(ctx, d.id) { it.status() }?.let { heard[d.id] = it }
            done(d.id)
        }
    }

    /** Sets one point of one device to [value]; [done] once the device has said how it stands now. */
    fun set(ctx: Context, id: String, dp: Int, value: Any, done: (String) -> Unit) = pool.execute {
        withDevice(ctx, id) { it.set(JSONObject().put(dp.toString(), value)) }?.let { merge(id, it) }
        done(id)
    }

    /** What a device reported, over what it had said before (a report names only what changed). A new object each time:
     *  the page and the player read the old one meanwhile. */
    private fun merge(id: String, dps: JSONObject) {
        val now = JSONObject(heard[id]?.toString() ?: "{}")
        dps.keys().forEach { k -> now.put(k, dps.get(k)) }
        heard[id] = now
    }

    /** A button of the gate: pressed and let go, a second apart, whether or not the relay lets go by itself. */
    fun press(ctx: Context, id: String, dp: Int, done: (String) -> Unit) = pool.execute {
        val ok = withDevice(ctx, id) { link ->
            link.set(JSONObject().put(dp.toString(), true))
            Thread.sleep(1_000)
            link.set(JSONObject().put(dp.toString(), false))
            true
        }
        if (ok == null && failed[id] == null) failed[id] = "far"
        done(id)
    }

    /** One device at a time: a connection, [work] on it, closed. Tried twice; a device not where it was is looked for. */
    private fun <T> withDevice(ctx: Context, id: String, work: (Link) -> T?): T? {
        val d = device(ctx, id) ?: return null
        synchronized(locks.getOrPut(id) { Any() }) {
            for (attempt in 0..1) {
                var at = where?.optJSONArray(id)
                if (at == null) { listen(ctx); at = where?.optJSONArray(id) }
                if (at == null) { failed[id] = "far"; return null }
                try {
                    Link(d, at.optString(0), at.optString(1)).use { link ->
                        link.open()
                        val r = work(link)
                        failed.remove(id)
                        return r
                    }
                } catch (e: KeyError) {
                    failed[id] = "key"; return null
                } catch (e: Exception) {
                    failed[id] = "far"
                    if (attempt == 0) {
                        // not answering where it was: it may have been given another address
                        if (e is java.net.ConnectException || e is java.net.NoRouteToHostException || e is SocketTimeoutException) listen(ctx)
                        Thread.sleep(200)
                    }
                }
            }
            return null
        }
    }

    // ---------- where the devices are ----------

    private val UDP_KEY: ByteArray = MessageDigest.getInstance("MD5").digest("yGAdlopoPVldABfn".toByteArray())

    /**
     * Listens for the devices' announcements (each says its address and protocol every few seconds) until every device
     * has been heard or [LISTEN_MS] has passed. Not again within half a minute: every device that needs it waits for the
     * same listening. Wi-Fi drops broadcasts to save power unless asked not to (the multicast lock). The newer devices
     * (3.5, an air conditioner's module) are asked as well: they answer "who is here" on UDP 7000. Our own question comes
     * back to us too, and names no device.
     */
    @Synchronized fun listen(ctx: Context) {
        load(ctx)
        if (SystemClock.uptimeMillis() - listenedAt < 30_000 && listenedAt > 0) return
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = try { wifi?.createMulticastLock("veo-home")?.apply { setReferenceCounted(false); acquire() } } catch (e: Exception) { null }
        val socks = listOf(6666, 6667, 7000).mapNotNull { port ->
            try { DatagramSocket(null).apply { reuseAddress = true; broadcast = true; soTimeout = 250; bind(InetSocketAddress(port)) } } catch (e: Exception) { null }
        }
        val asker = socks.firstOrNull { it.localPort == 7000 }
        val me = localAddress()
        val want = devices.orEmpty().map { it.id }.toMutableSet()
        val w = where ?: JSONObject()
        try {
            val end = SystemClock.uptimeMillis() + LISTEN_MS
            val buf = ByteArray(2048)
            var askedAt = 0L
            while (SystemClock.uptimeMillis() < end && want.isNotEmpty() && socks.isNotEmpty()) {
                if (asker != null && me != null && SystemClock.uptimeMillis() - askedAt > 2_000) {
                    askedAt = SystemClock.uptimeMillis()
                    val ask = whoIsHere(me.first)
                    for (to in listOfNotNull("255.255.255.255", me.second).distinct())
                        try { asker.send(DatagramPacket(ask, ask.size, java.net.InetAddress.getByName(to), 7000)) } catch (e: Exception) {}
                }
                for (s in socks) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { s.receive(pkt) } catch (e: SocketTimeoutException) { continue } catch (e: IOException) { continue }
                    val info = announcement(buf, pkt.length) ?: continue
                    val id = info.optString("gwId").ifEmpty { info.optString("devId") }
                    val ip = info.optString("ip").ifEmpty { pkt.address?.hostAddress.orEmpty() }
                    if (id.isNotEmpty() && ip.isNotEmpty()) {
                        w.put(id, JSONArray().put(ip).put(info.optString("version", "3.3")))
                        want.remove(id)
                    }
                }
            }
        } finally {
            socks.forEach { it.close() }
            try { lock?.release() } catch (e: Exception) {}
            listenedAt = SystemClock.uptimeMillis()
        }
        where = w
        save(ctx, raw)
    }

    /** A device's announcement: plain JSON (old devices) or encrypted with the key every Tuya device knows - in the
     *  newer frame (6699, AES-GCM) by the newer ones. */
    private fun announcement(b: ByteArray, n: Int): JSONObject? = try {
        val text = if (n >= 50 && ByteBuffer.wrap(b).getInt(0) == 0x6699) {
            val len = ByteBuffer.wrap(b).getInt(14)
            if (len < 29 || 18 + len > n) null
            else String(gcm(UDP_KEY, b.copyOfRange(18, 30), b.copyOfRange(30, 18 + len), b.copyOfRange(4, 18), false), Charsets.UTF_8)
        } else {
            val len = ByteBuffer.wrap(b, 12, 4).int
            val end = minOf(n, 16 + len) - 8
            if (end <= 20) null else {
                val pl = b.copyOfRange(20, end)
                if (pl[0] == '{'.code.toByte()) String(pl, Charsets.UTF_8) else String(aes(UDP_KEY, pl, false), Charsets.UTF_8)
            }
        }
        val a = text?.indexOf('{') ?: -1; val z = text?.lastIndexOf('}') ?: -1
        if (text != null && a >= 0 && z > a) JSONObject(text.substring(a, z + 1)) else null
    } catch (e: Exception) { null }

    /** "Who is here" (REQ_DEVINFO), as the newer devices expect it: they answer to the address it names, on UDP 7000. */
    private fun whoIsHere(ip: String): ByteArray {
        val plain = JSONObject().put("from", "app").put("ip", ip).toString().toByteArray()
        val head = ByteBuffer.allocate(18).putInt(0x6699).putShort(0).putInt(0).putInt(0x25).putInt(12 + plain.size + 16).array()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        return head + iv + gcm(UDP_KEY, iv, plain, head.copyOfRange(4, 18), true) + byteArrayOf(0, 0, 0x99.toByte(), 0x66)
    }

    /** This box's address on the home network, and its network's broadcast address - Wi-Fi or Ethernet before anything else. */
    private fun localAddress(): Pair<String, String?>? = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
            .flatMap { it.interfaceAddresses }
            .firstOrNull { it.address is java.net.Inet4Address && it.address.isSiteLocalAddress }
            ?.let { it.address.hostAddress.orEmpty() to it.broadcast?.hostAddress }
    } catch (e: Exception) { null }

    // ---------- the protocol ----------

    private class KeyError : Exception()

    private fun aes(key: ByteArray, data: ByteArray, encrypt: Boolean, pad: Boolean = true): ByteArray =
        Cipher.getInstance(if (pad) "AES/ECB/PKCS5Padding" else "AES/ECB/NoPadding").run {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES")); doFinal(data)
        }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** AES-GCM, as 3.5 speaks it: sealed comes out with its 16-byte tag after it, and is opened with the tag after it. */
    private fun gcm(key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray?, encrypt: Boolean): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            if (aad != null) updateAAD(aad)
            doFinal(data)
        }

    /** commands that carry no version in front of what they say */
    private val NO_HEADER = setOf(0x03, 0x04, 0x05, 0x09, 0x0a, 0x10, 0x12, 0x40)

    private fun dpsOf(o: JSONObject?): JSONObject? = o?.optJSONObject("dps") ?: o?.optJSONObject("data")?.optJSONObject("dps")

    /** One connection to one device, in the protocol it announced: 3.3, 3.4 or 3.5 (anything else is spoken to as 3.3). */
    private class Link(val dev: Device, ip: String, said: String) : java.io.Closeable {
        private val sock = Socket().apply { soTimeout = 2_500; tcpNoDelay = true; connect(InetSocketAddress(ip, 6668), 2_500) }
        private val input = DataInputStream(sock.getInputStream())
        private val output = sock.getOutputStream()
        private val real = dev.key.toByteArray(Charsets.UTF_8)
        private var key = real
        private var seq = 0
        private val v34 = said == "3.4"
        /** 3.5: 3.4's conversation in another frame (6699), sealed with AES-GCM instead of AES-ECB and an HMAC */
        private val v35 = said == "3.5"
        private val newer = v34 || v35
        private val version = if (v35) "3.5" else if (v34) "3.4" else "3.3"

        /** 3.4 and 3.5: a session key, agreed from a number each side picks - the device proves it knows the key, and so do we. */
        fun open() {
            if (!newer) return
            val local = ByteArray(16).also { SecureRandom().nextBytes(it) }
            send(0x03, local)
            // 3.5 opens every frame as it reads it (a wrong key fails its tag there); 3.4's answer is opened here
            val resp = try { if (v35) until(0x04) else aes(real, until(0x04), false) } catch (e: java.security.GeneralSecurityException) { throw KeyError() }
            if (resp.size < 48 || !hmac(real, local).contentEquals(resp.copyOfRange(16, 48))) throw KeyError()
            val remote = resp.copyOfRange(0, 16)
            send(0x05, hmac(real, remote))
            val mix = ByteArray(16) { (local[it].toInt() xor remote[it].toInt()).toByte() }
            key = if (v35) gcm(real, local.copyOfRange(0, 12), mix, null, true).copyOfRange(0, 16) else aes(real, mix, true, pad = false)
        }

        fun status(): JSONObject? {
            val cmd = if (newer) 0x10 else 0x0a
            val ask = if (newer) JSONObject() else JSONObject().put("gwId", dev.id).put("devId", dev.id).put("uid", dev.id).put("t", now().toString())
            send(cmd, ask.toString().toByteArray())
            return dpsOf(decode(until(cmd)))
        }

        /** Sets [dps]; the device then reports how it stands (command 8). A device that says nothing is asked. */
        fun set(dps: JSONObject): JSONObject? {
            if (newer) send(0x0d, JSONObject().put("protocol", 5).put("t", now()).put("data", JSONObject().put("dps", dps)).toString().toByteArray())
            else send(0x07, JSONObject().put("devId", dev.id).put("uid", dev.id).put("t", now().toString()).put("dps", dps).toString().toByteArray())
            val end = SystemClock.uptimeMillis() + 2_000
            while (SystemClock.uptimeMillis() < end) {
                val (cmd, body) = try { frame() } catch (e: SocketTimeoutException) { break }
                if (cmd == 8) dpsOf(decode(body))?.let { return it }
            }
            return status()
        }

        private fun now() = System.currentTimeMillis() / 1000

        private fun send(cmd: Int, raw: ByteArray) {
            val header = if (cmd in NO_HEADER) ByteArray(0) else version.toByteArray() + ByteArray(12)
            if (v35) {
                // 6699, the frame's own number, command and length (what the seal covers besides the words), a fresh IV,
                // the sealed words and their tag, 9966
                val plain = header + raw
                val head = ByteBuffer.allocate(18).putInt(0x6699).putShort(0).putInt(++seq).putInt(cmd).putInt(12 + plain.size + 16).array()
                val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                output.write(head + iv + gcm(key, iv, plain, head.copyOfRange(4, 18), true) + byteArrayOf(0, 0, 0x99.toByte(), 0x66))
                output.flush()
                return
            }
            // 3.3 encrypts and puts the version in front; 3.4 puts the version in front and encrypts it all
            val payload = if (v34) aes(key, header + raw, true) else header + aes(key, raw, true)
            val tail = if (v34) 36 else 8
            val body = ByteBuffer.allocate(16 + payload.size).putInt(0x55AA).putInt(++seq).putInt(cmd).putInt(payload.size + tail).put(payload).array()
            val check = if (v34) hmac(key, body) else ByteBuffer.allocate(4).putInt(CRC32().apply { update(body) }.value.toInt()).array()
            output.write(body + check + byteArrayOf(0, 0, 0xAA.toByte(), 0x55))
            output.flush()
        }

        /** One frame: its command, and what it carries (after the return code a reply starts with). 3.5's comes opened:
         *  its return code is inside the seal. */
        private fun frame(): Pair<Int, ByteArray> {
            if (v35) {
                val head = ByteArray(18)
                input.readFully(head)
                val b = ByteBuffer.wrap(head)
                if (b.getInt(0) != 0x6699) throw IOException("not a Tuya frame")
                val len = b.getInt(14)
                if (len < 28 || len > 65_536) throw IOException("frame length $len")
                val rest = ByteArray(len + 4)
                input.readFully(rest)
                var body = gcm(key, rest.copyOfRange(0, 12), rest.copyOfRange(12, len), head.copyOfRange(4, 18), false)
                if (body.size >= 4 && body[0] == 0.toByte() && body[1] == 0.toByte() && body[2] == 0.toByte()) body = body.copyOfRange(4, body.size)
                return b.getInt(10) to body
            }
            val head = ByteArray(16)
            input.readFully(head)
            val b = ByteBuffer.wrap(head)
            if (b.getInt(0) != 0x55AA) throw IOException("not a Tuya frame")
            val len = b.getInt(12)
            if (len < 8 || len > 65_536) throw IOException("frame length $len")
            val rest = ByteArray(len)
            input.readFully(rest)
            var body = rest.copyOfRange(0, len - (if (v34) 36 else 8))
            if (body.size >= 4 && body[0] == 0.toByte() && body[1] == 0.toByte() && body[2] == 0.toByte()) body = body.copyOfRange(4, body.size)
            return b.getInt(8) to body
        }

        /** Reads until the answer to [cmd]; a report the device sends meanwhile is not lost. */
        private fun until(cmd: Int): ByteArray {
            while (true) {
                val (c, body) = frame()
                if (c == cmd) return body
                if (c == 8) dpsOf(try { decode(body) } catch (e: Exception) { null })?.let { merge(dev.id, it) }
            }
        }

        private fun decode(body: ByteArray): JSONObject? {
            if (body.isEmpty()) return null
            var b = body
            if (v35) { if (b.size >= 15 && String(b, 0, 3) == "3.5") b = b.copyOfRange(15, b.size) }
            else if (v34) { b = aes(key, b, false); if (b.size >= 15 && String(b, 0, 3) == "3.4") b = b.copyOfRange(15, b.size) }
            else { if (b.size >= 15 && String(b, 0, 3) == "3.3") b = b.copyOfRange(15, b.size); b = aes(key, b, false) }
            val text = String(b, Charsets.UTF_8)
            val a = text.indexOf('{')
            return if (a >= 0) JSONObject(text.substring(a)) else null
        }

        override fun close() { try { sock.close() } catch (e: Exception) {} }
    }
}
