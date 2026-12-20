package com.veo.player

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Telegram as a source of videos (#533): the household member's own account, through TDLib (built by tdlib.yml, JSON
 * interface). Only the channels the viewer added are ever read or handed to the page; TDLib hears of every chat the
 * account has, and none of that crosses the bridge. The client runs only while something asks for it (sign-in, a scan,
 * a film) and closes after [IDLE_MS]. The sign-in lives in TDLib's database under noBackupFilesDir: never in the page's
 * storage, never in a backup. A film is played from a local HTTP server ([Stream]) that asks TDLib for the part the
 * player is reading; what it downloaded is deleted when the film ends.
 */
object Telegram {
    private const val TAG = "Telegram"
    private const val IDLE_MS = 10 * 60_000L
    /** The folder, in Telegram itself, whose channels the TV reads (see [syncFolder]). */
    private const val FOLDER = "VEO"

    private val lib: Boolean by lazy {
        runCatching { System.loadLibrary("tdjsonjava"); true }.getOrElse { Log.w(TAG, "no TDLib in this build"); false }
    }
    /** The build has TDLib and an api id (both come from CI; a build without them has no Telegram). */
    fun available() = BuildConfig.TG_API_ID != 0 && BuildConfig.TG_API_HASH.isNotEmpty() && lib

    private lateinit var app: Context
    @Volatile private var client = 0
    private val pending = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    private val seq = AtomicLong()
    @Volatile private var lastUse = 0L
    @Volatile private var wantQr = false
    /** The account's folders as TDLib last announced them ([chatFolderInfo]); null until it has. */
    @Volatile private var folders: JSONArray? = null

    /** signedOut | starting | qr | password | ready | error - and the QR's link while it is "qr". */
    @Volatile var state = "signedOut"; private set
    @Volatile var qrLink = ""; private set
    @Volatile var hint = ""; private set
    /** Told of every change of [state] (MainActivity hands it to the page). */
    @Volatile var onState: (() -> Unit)? = null

    private fun dir(c: Context) = File(c.noBackupFilesDir, "tg").apply { mkdirs() }
    private fun filesDir(c: Context) = File(c.cacheDir, "tg-files")

    fun stateJson(): String = JSONObject().put("state", if (!available()) "off" else state).put("qr", qrLink).put("hint", hint)
        .put("signedIn", ::app.isInitialized && File(dir(app), "db/td.binlog").exists()).toString()

    /** Knows where its files are, without starting anything (MainActivity, at start): [stateJson] can say whether it is signed in. */
    fun attach(c: Context) { if (!::app.isInitialized) app = c.applicationContext }

    private fun setState(s: String) { state = s; if (s != "qr") qrLink = ""; onState?.invoke() }

    /** Starts the client if it is not running. Nothing that was downloaded is kept from an earlier run. */
    @Synchronized fun ensure(c: Context) {
        app = c.applicationContext
        lastUse = System.currentTimeMillis()
        if (client != 0 || !available()) return
        filesDir(app).deleteRecursively()
        org.drinkless.tdlib.JsonClient.execute("""{"@type":"setLogVerbosityLevel","new_verbosity_level":1}""")
        client = org.drinkless.tdlib.JsonClient.createClientId()
        setState("starting")
        val me = client
        Thread({ loop(me) }, "tg-receive").start()
        send(JSONObject().put("@type", "getOption").put("name", "version"))
        Thread({
            while (client == me) {
                Thread.sleep(30_000)
                if (client == me && stream == null && System.currentTimeMillis() - lastUse > IDLE_MS && state != "qr" && state != "password") close()
            }
        }, "tg-idle").start()
    }

    @Synchronized private fun close() {
        if (client == 0) return
        send(JSONObject().put("@type", "close"))
    }

    private fun loop(me: Int) {
        while (client == me) {
            val text = org.drinkless.tdlib.JsonClient.receive(1.0) ?: continue
            val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
            o.optString("@extra").takeIf { it.isNotEmpty() }?.let { pending.remove(it)?.complete(o); return@let }
            when (o.optString("@type")) {
                "updateAuthorizationState" -> onAuth(o.getJSONObject("authorization_state"))
                "updateChatFolders" -> folders = o.optJSONArray("chat_folders") ?: JSONArray()
            }
        }
    }

    private fun onAuth(a: JSONObject) {
        when (a.optString("@type")) {
            "authorizationStateWaitTdlibParameters" -> send(JSONObject()
                .put("@type", "setTdlibParameters")
                .put("database_directory", File(dir(app), "db").path)
                .put("files_directory", filesDir(app).path)
                .put("database_encryption_key", "")
                .put("use_file_database", true).put("use_chat_info_database", true)
                .put("use_message_database", false).put("use_secret_chats", false)
                .put("api_id", BuildConfig.TG_API_ID).put("api_hash", BuildConfig.TG_API_HASH)
                .put("system_language_code", "he").put("device_model", "VEO " + android.os.Build.MODEL)
                .put("system_version", "Android " + android.os.Build.VERSION.RELEASE)
                .put("application_version", BuildConfig.VERSION_NAME))
            "authorizationStateWaitPhoneNumber" ->
                if (wantQr) send(JSONObject().put("@type", "requestQrCodeAuthentication").put("other_user_ids", JSONArray()))
                else setState("signedOut")
            "authorizationStateWaitOtherDeviceConfirmation" -> { qrLink = a.optString("link"); setState("qr") }
            "authorizationStateWaitPassword" -> { hint = a.optString("password_hint"); setState("password") }
            "authorizationStateReady" -> { wantQr = false; setState("ready") }
            "authorizationStateClosed" -> { client = 0; pending.values.forEach { it.complete(JSONObject().put("@type", "error").put("message", "closed")) }; pending.clear(); setState("signedOut") }
            "authorizationStateLoggingOut", "authorizationStateClosing" -> {}
            else -> setState("error")
        }
    }

    private fun send(req: JSONObject) { if (client != 0) org.drinkless.tdlib.JsonClient.send(client, req.toString()) }

    /** Sends [req] and waits for its answer; an "error" answer is thrown. Not on the UI thread. */
    fun call(req: JSONObject, timeoutMs: Long = 20_000): JSONObject {
        check(client != 0) { "telegram not running" }
        lastUse = System.currentTimeMillis()
        val id = "r" + seq.incrementAndGet()
        val f = CompletableFuture<JSONObject>()
        pending[id] = f
        send(req.put("@extra", id))
        val o = try { f.get(timeoutMs, TimeUnit.MILLISECONDS) } finally { pending.remove(id) }
        if (o.optString("@type") == "error") throw IOException("tg ${o.optInt("code")}: ${o.optString("message")}")
        return o
    }

    private fun ready(c: Context, waitMs: Long = 15_000): Boolean {
        ensure(c)
        val until = System.currentTimeMillis() + waitMs
        while (state == "starting" && System.currentTimeMillis() < until) Thread.sleep(50)
        return state == "ready"
    }

    // ---- sign-in (the QR is drawn by the page; a 2FA password is typed by the viewer on the TV) ----

    fun login(c: Context) {
        wantQr = true
        ensure(c)
        if (state == "signedOut") send(JSONObject().put("@type", "requestQrCodeAuthentication").put("other_user_ids", JSONArray()))
    }

    fun password(pw: String) = send(JSONObject().put("@type", "checkAuthenticationPassword").put("password", pw))

    fun logout(c: Context) {
        ensure(c)
        send(JSONObject().put("@type", "logOut"))
        chatsFile(c).delete(); indexFile(c).delete()
    }

    // ---- the chosen channels ----

    private fun chatsFile(c: Context) = File(dir(c), "chats.json")
    private fun indexFile(c: Context) = File(dir(c), "index.json")

    /** [{id, title, username, on}] - the only chats this app reads. */
    @Synchronized fun chats(c: Context): JSONArray = runCatching { JSONArray(chatsFile(c).readText()) }.getOrDefault(JSONArray())
    @Synchronized private fun saveChats(c: Context, a: JSONArray) = chatsFile(c).writeText(a.toString())
    private fun chosen(c: Context, chatId: Long): Boolean {
        val a = chats(c)
        return (0 until a.length()).any { a.getJSONObject(it).optLong("id") == chatId }
    }

    /** Adds a channel by its link (t.me/name, t.me/s/name, @name, t.me/+invite). Answers the channel's {id, title}. */
    fun addChat(c: Context, link: String): String {
        if (!ready(c)) throw IOException("not signed in")
        val l = link.trim().removePrefix("https://").removePrefix("http://").removePrefix("www.")
        val chat = when {
            l.contains("t.me/+") || l.contains("t.me/joinchat/") -> {
                val info = call(JSONObject().put("@type", "checkChatInviteLink").put("invite_link", "https://$l"))
                val id = info.optLong("chat_id")
                if (id != 0L) call(JSONObject().put("@type", "getChat").put("chat_id", id))
                else call(JSONObject().put("@type", "joinChatByInviteLink").put("invite_link", "https://$l"))
            }
            else -> {
                val name = l.removePrefix("t.me/s/").removePrefix("t.me/").removePrefix("@").substringBefore('/').substringBefore('?')
                call(JSONObject().put("@type", "searchPublicChat").put("username", name))
            }
        }
        val id = chat.getLong("id")
        val a = chats(c)
        val entry = JSONObject().put("id", id).put("title", chat.optString("title")).put("link", link.trim()).put("on", true)
        val at = (0 until a.length()).firstOrNull { a.getJSONObject(it).optLong("id") == id }
        if (at != null) a.put(at, entry) else a.put(entry)
        saveChats(c, a)
        return entry.toString()
    }

    /**
     * Public channels whose name matches [q], as Telegram's own search finds them: [{id, title, username, members}].
     * Only channels (never a person or a group); nothing is joined or added until the viewer picks one.
     */
    fun searchChats(c: Context, q: String): String {
        if (!ready(c)) throw IOException("not signed in")
        val ids = call(JSONObject().put("@type", "searchPublicChats").put("query", q).put("type_filter", JSONObject().put("@type", "searchChatTypeFilterChannel"))).optJSONArray("chat_ids") ?: JSONArray()
        val out = JSONArray()
        for (k in 0 until minOf(ids.length(), 20)) {
            val chat = runCatching { call(JSONObject().put("@type", "getChat").put("chat_id", ids.getLong(k))) }.getOrNull() ?: continue
            val t = chat.optJSONObject("type")
            if (t?.optString("@type") != "chatTypeSupergroup" || !t.optBoolean("is_channel")) continue
            val sg = runCatching { call(JSONObject().put("@type", "getSupergroup").put("supergroup_id", t.getLong("supergroup_id"))) }.getOrNull()
            val user = sg?.optJSONObject("usernames")?.optJSONArray("active_usernames")?.optString(0).orEmpty()
            if (user.isEmpty()) continue
            out.put(JSONObject().put("id", chat.getLong("id")).put("title", chat.optString("title")).put("username", user)
                .put("members", sg?.optInt("member_count") ?: 0))
        }
        return out.toString()
    }

    /**
     * Makes a chosen channel known to this run of TDLib. A channel that was never joined is known only from the search that
     * found it: after a restart getMessage and searchChatMessages answer "Chat not found" until it is found again.
     */
    private fun loadChat(c: Context, chatId: Long) {
        if (runCatching { call(JSONObject().put("@type", "getChat").put("chat_id", chatId)) }.isSuccess) return
        val a = chats(c)
        val link = (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optLong("id") == chatId }?.optString("link").orEmpty()
        val l = link.trim().removePrefix("https://").removePrefix("http://").removePrefix("www.")
        when {
            l.isEmpty() -> {}
            l.contains("t.me/+") || l.contains("t.me/joinchat/") -> runCatching { call(JSONObject().put("@type", "checkChatInviteLink").put("invite_link", "https://$l")) }
            else -> runCatching { call(JSONObject().put("@type", "searchPublicChat").put("username", l.removePrefix("t.me/s/").removePrefix("t.me/").removePrefix("@").substringBefore('/').substringBefore('?'))) }
        }
    }

    fun setChat(c: Context, chatId: Long, on: Boolean?) {
        val a = chats(c)
        val out = JSONArray()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optLong("id") != chatId) out.put(o) else if (on != null) out.put(o.put("on", on))   // null = remove
        }
        saveChats(c, out)
        if (on == null) synchronized(this) {
            val idx = index(c); idx.remove(chatId.toString()); indexFile(c).writeText(idx.toString())
        }
    }

    /**
     * The Telegram folder named VEO (#533): a channel the viewer puts in it, in Telegram itself, is one of the chosen channels,
     * and leaves them when it is taken out - nothing is typed on the TV. Only channels: a person or a group in that folder is
     * never read. A channel added by its link stays whatever the folder holds. Unknown (no answer from TDLib): nothing changes.
     */
    fun syncFolder(c: Context) {
        val until = System.currentTimeMillis() + 3000
        while (folders == null && System.currentTimeMillis() < until) Thread.sleep(50)
        val all = folders ?: return
        val f = (0 until all.length()).map { all.getJSONObject(it) }
            .firstOrNull { it.optJSONObject("name")?.optJSONObject("text")?.optString("text")?.trim().equals(FOLDER, true) }
        val ids = if (f == null) emptySet() else runCatching {
            val cf = call(JSONObject().put("@type", "getChatFolder").put("chat_folder_id", f.getInt("id")))
            val set = LinkedHashSet<Long>()
            for (key in listOf("pinned_chat_ids", "included_chat_ids")) cf.optJSONArray(key)?.let { a -> for (k in 0 until a.length()) set.add(a.getLong(k)) }
            set
        }.getOrElse { Log.w(TAG, "folder: ${it.message}"); return }
        val a = chats(c)
        val out = JSONArray()
        val seen = HashSet<Long>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optBoolean("folder") && o.optLong("id") !in ids) continue      // taken out of the folder
            out.put(o); seen.add(o.optLong("id"))
        }
        for (id in ids) if (id !in seen) {
            val chat = runCatching { call(JSONObject().put("@type", "getChat").put("chat_id", id)) }.getOrNull() ?: continue
            val t = chat.optJSONObject("type")
            if (t?.optString("@type") != "chatTypeSupergroup" || !t.optBoolean("is_channel")) continue
            out.put(JSONObject().put("id", id).put("title", chat.optString("title")).put("link", "").put("on", true).put("folder", true))
        }
        saveChats(c, out)
    }

    // ---- the index: what videos the chosen channels hold, newest first, read a little at a time ----

    @Synchronized private fun index(c: Context): JSONObject = runCatching { JSONObject(indexFile(c).readText()) }.getOrDefault(JSONObject())

    /**
     * Reads what is new in every enabled channel since the last scan (at most [max] messages per channel and filter on the
     * first scan), keeps it in the index and answers every enabled channel's items. Never a full history: a first scan reads
     * the newest [max]; [deeper] reads [max] more from where the last one stopped.
     */
    fun scan(c: Context, max: Int = 400, deeper: Boolean = false): String {
        if (!ready(c)) throw IOException("not signed in")
        syncFolder(c)
        val chats = chats(c)
        val idx = index(c)
        for (i in 0 until chats.length()) {
            val ch = chats.getJSONObject(i)
            if (!ch.optBoolean("on", true)) continue
            val id = ch.getLong("id")
            loadChat(c, id)
            val e = idx.optJSONObject(id.toString()) ?: JSONObject().put("items", JSONArray()).put("top", 0L).put("oldest", 0L)
            val have = HashSet<Long>().apply { val it0 = e.getJSONArray("items"); for (k in 0 until it0.length()) add(it0.getJSONObject(k).getLong("msg")) }
            var top = e.optLong("top")
            for (filter in listOf("searchMessagesFilterVideo", "searchMessagesFilterDocument")) {
                var from = if (deeper) e.optLong("oldest") else 0L
                var read = 0
                while (read < max) {
                    val r = runCatching {
                        call(JSONObject().put("@type", "searchChatMessages").put("chat_id", id).put("query", "")
                            .put("from_message_id", from).put("offset", 0).put("limit", 100)
                            .put("filter", JSONObject().put("@type", filter)))
                    }.getOrElse { Log.w(TAG, "scan $id: ${it.message}"); break }
                    val msgs = r.optJSONArray("messages") ?: break
                    if (msgs.length() == 0) break
                    var reachedKnown = false
                    for (k in 0 until msgs.length()) {
                        val m = msgs.getJSONObject(k)
                        val mid = m.getLong("id")
                        if (!deeper && mid <= e.optLong("top")) { reachedKnown = true; break }
                        if (mid !in have) itemOf(id, m)?.let { e.getJSONArray("items").put(it); have.add(mid) }
                        top = maxOf(top, mid)
                        from = mid
                    }
                    read += msgs.length()
                    val next = r.optLong("next_from_message_id")
                    if (reachedKnown || next == 0L) break
                    from = next
                }
                if (e.optLong("oldest") == 0L || from < e.optLong("oldest")) e.put("oldest", from)
            }
            e.put("top", top).put("title", ch.optString("title")).put("at", System.currentTimeMillis())
            idx.put(id.toString(), e)
        }
        synchronized(this) { indexFile(c).writeText(idx.toString()) }
        return items(c)
    }

    /**
     * Looks for [query] in every enabled channel, however far back (a title page with no source asks this): Telegram's own
     * search over captions and file names. What is found joins the index; the answer is the found items, with their channel.
     */
    fun find(c: Context, query: String): String {
        if (!ready(c)) throw IOException("not signed in")
        val chats = chats(c)
        val idx = index(c)
        val found = JSONArray()
        for (i in 0 until chats.length()) {
            val ch = chats.getJSONObject(i)
            if (!ch.optBoolean("on", true)) continue
            val id = ch.getLong("id")
            loadChat(c, id)
            val e = idx.optJSONObject(id.toString()) ?: JSONObject().put("items", JSONArray()).put("top", 0L).put("oldest", 0L)
            val have = HashSet<Long>().apply { val a = e.getJSONArray("items"); for (k in 0 until a.length()) add(a.getJSONObject(k).getLong("msg")) }
            for (filter in listOf("searchMessagesFilterVideo", "searchMessagesFilterDocument")) {
                val r = runCatching {
                    call(JSONObject().put("@type", "searchChatMessages").put("chat_id", id).put("query", query)
                        .put("from_message_id", 0).put("offset", 0).put("limit", 30).put("filter", JSONObject().put("@type", filter)))
                }.getOrElse { Log.w(TAG, "find $id: ${it.message}"); continue }
                val msgs = r.optJSONArray("messages") ?: continue
                for (k in 0 until msgs.length()) {
                    val item = itemOf(id, msgs.getJSONObject(k)) ?: continue
                    if (have.add(item.getLong("msg"))) e.getJSONArray("items").put(item)
                    found.put(JSONObject(item.toString()).put("ct", ch.optString("title")))
                }
            }
            if (!idx.has(id.toString())) e.put("title", ch.optString("title"))
            idx.put(id.toString(), e)
        }
        synchronized(this) { indexFile(c).writeText(idx.toString()) }
        return found.toString()
    }

    /** Every enabled channel's indexed items, as the page reads them: [{chat, msg, name, caption, size, dur, w, h, uid, date}]. */
    fun items(c: Context): String {
        val chats = chats(c)
        val idx = index(c)
        val out = JSONArray()
        for (i in 0 until chats.length()) {
            val ch = chats.getJSONObject(i)
            if (!ch.optBoolean("on", true)) continue
            val a = idx.optJSONObject(ch.getLong("id").toString())?.optJSONArray("items") ?: continue
            for (k in 0 until a.length()) out.put(a.getJSONObject(k).put("ct", ch.optString("title")))
        }
        return out.toString()
    }

    private val VIDEO_EXT = Regex("\\.(mkv|mp4|m4v|avi|mov|ts|webm)$", RegexOption.IGNORE_CASE)

    /** A message's video, or null: a video, or a document that is one (by type or by name). */
    private fun itemOf(chat: Long, m: JSONObject): JSONObject? {
        val content = m.optJSONObject("content") ?: return null
        val caption = content.optJSONObject("caption")?.optString("text").orEmpty()
        val (name, mime, file, dur, w, h) = when (content.optString("@type")) {
            "messageVideo" -> content.getJSONObject("video").let { v ->
                Six(v.optString("file_name"), v.optString("mime_type"), v.getJSONObject("video"), v.optInt("duration"), v.optInt("width"), v.optInt("height"))
            }
            "messageDocument" -> content.getJSONObject("document").let { d ->
                val n = d.optString("file_name"); val mt = d.optString("mime_type")
                if (!mt.startsWith("video/") && !VIDEO_EXT.containsMatchIn(n)) return null
                Six(n, mt, d.getJSONObject("document"), 0, 0, 0)
            }
            else -> return null
        }
        val size = file.optLong("size").takeIf { it > 0 } ?: file.optLong("expected_size")
        if (size < 50L * 1024 * 1024) return null                   // a clip or a trailer, not a film or an episode
        return JSONObject().put("chat", chat).put("msg", m.getLong("id")).put("name", name).put("mime", mime)
            .put("caption", caption.take(600)).put("size", size).put("dur", dur).put("w", w).put("h", h)
            .put("uid", file.optJSONObject("remote")?.optString("unique_id").orEmpty()).put("date", m.optLong("date"))
    }
    private data class Six(val a: String, val b: String, val c: JSONObject, val d: Int, val e: Int, val f: Int)

    // ---- playing ----

    @Volatile private var stream: Stream? = null

    /** Opens a local address for a chosen channel's message's video. Answers the address. */
    fun open(c: Context, chatId: Long, msgId: Long): String {
        require(chosen(c, chatId)) { "not a chosen channel" }
        if (!ready(c)) throw IOException("not signed in")
        loadChat(c, chatId)
        val m = call(JSONObject().put("@type", "getMessage").put("chat_id", chatId).put("message_id", msgId))
        val content = m.getJSONObject("content")
        val (file, name) = when (content.optString("@type")) {
            "messageVideo" -> content.getJSONObject("video").let { it.getJSONObject("video") to it.optString("file_name") }
            "messageDocument" -> content.getJSONObject("document").let { it.getJSONObject("document") to it.optString("file_name") }
            else -> throw IOException("e:gone")
        }
        stopStream()
        val s = Stream(file.getInt("id"), file.optLong("size").takeIf { it > 0 } ?: file.optLong("expected_size"), name.ifBlank { "video.mp4" })
        s.start()
        stream = s
        return s.url
    }

    /** The film ended: stop downloading it and delete what was downloaded. */
    fun stopStream() {
        val s = stream ?: return
        stream = null
        s.stop()
        Thread {
            runCatching { call(JSONObject().put("@type", "cancelDownloadFile").put("file_id", s.fileId).put("only_if_pending", false)) }
            runCatching { call(JSONObject().put("@type", "deleteFile").put("file_id", s.fileId)) }
        }.start()
    }

    /**
     * Serves one Telegram file over http://127.0.0.1 with Range. A read asks TDLib to download from where it is reading
     * (one place at a time per file: a newer read moves the download there, which is what a seek needs) and waits for the
     * bytes to be there. A newer connection closes the ones before it - the player reads through one at a time, and the
     * one it left would otherwise keep pulling the download back to where it was.
     */
    class Stream(val fileId: Int, private val size: Long, private val name: String) {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        @Volatile private var closed = false
        private val conns = ConcurrentHashMap<Long, Socket>()
        private val nextId = AtomicLong()
        @Volatile private var current = 0L
        val url get() = "http://127.0.0.1:${socket.localPort}/${Uri.encode(name)}"

        fun start() = Thread({
            while (!closed) {
                val s = try { socket.accept() } catch (_: IOException) { break }
                Thread { serve(s) }.start()
            }
        }, "tg-stream").start()

        fun stop() { closed = true; runCatching { socket.close() }; conns.values.forEach { runCatching { it.close() } } }

        private fun download(offset: Long) = runCatching {
            call(JSONObject().put("@type", "downloadFile").put("file_id", fileId).put("priority", 32)
                .put("offset", offset).put("limit", 0).put("synchronous", false))
        }.getOrNull()

        private fun prefix(offset: Long): Long = runCatching {
            call(JSONObject().put("@type", "getFileDownloadedPrefixSize").put("file_id", fileId).put("offset", offset)).let { it.optLong("size", it.optLong("count")) }   // fileDownloadedPrefixSize{size}; "count" before TDLib 1.8.?
        }.getOrDefault(0L)

        private fun serve(client: Socket) {
            val id = nextId.incrementAndGet()
            conns[id] = client
            var raf: RandomAccessFile? = null
            try {
                client.use { s ->
                    val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val requestLine = reader.readLine() ?: return
                    var start = 0L; var end = size - 1; var partial = false
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", true)) RANGE.find(line)?.destructured?.let { (a, b) ->
                            if (a.isNotEmpty()) { start = a.toLong(); if (b.isNotEmpty()) end = minOf(b.toLong(), size - 1) }
                            else if (b.isNotEmpty()) start = maxOf(0L, size - b.toLong())
                            partial = true
                        }
                    }
                    val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
                    if (start >= size || start > end) {
                        out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nConnection: close\r\n\r\n".toByteArray()); out.flush(); return
                    }
                    out.write(buildString {
                        append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                        append("Content-Type: ${mime(name)}\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n")
                        if (partial) append("Content-Range: bytes $start-$end/$size\r\n")
                        append("Connection: close\r\n\r\n")
                    }.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    if (requestLine.startsWith("HEAD")) return
                    // this connection is the reader now: the ones before it are let go
                    current = id
                    conns.forEach { (k, v) -> if (k < id) runCatching { v.close() } }
                    var path = download(start)?.optJSONObject("local")?.optString("path").orEmpty()
                    val buf = ByteArray(64 * 1024)
                    var pos = start
                    var asked = System.currentTimeMillis()
                    while (pos <= end && !closed && current == id) {
                        val have = prefix(pos)
                        if (have <= 0) {
                            // nothing here yet: make sure the download is here (TDLib may have finished an earlier range)
                            if (System.currentTimeMillis() - asked > 1500) { download(pos); asked = System.currentTimeMillis() }
                            Thread.sleep(40); continue
                        }
                        if (path.isEmpty()) path = runCatching { call(JSONObject().put("@type", "getFile").put("file_id", fileId)).getJSONObject("local").optString("path") }.getOrDefault("")
                        if (path.isEmpty()) { Thread.sleep(40); continue }
                        val f = raf ?: RandomAccessFile(path, "r").also { raf = it }
                        val chunkEnd = minOf(end + 1, pos + have)
                        f.seek(pos)
                        while (pos < chunkEnd) {
                            val n = f.read(buf, 0, minOf(buf.size.toLong(), chunkEnd - pos).toInt())
                            if (n < 0) break
                            out.write(buf, 0, n); pos += n
                        }
                        out.flush()
                    }
                }
            } catch (_: IOException) {
            } catch (_: InterruptedException) {
            } catch (_: RuntimeException) {
            } finally {
                conns.remove(id)
                runCatching { raf?.close() }
            }
        }

        private fun mime(n: String) = when (n.substringAfterLast('.').lowercase()) {
            "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "avi" -> "video/x-msvideo"; "ts" -> "video/mp2t"; "mov" -> "video/quicktime"
            else -> "video/mp4"
        }
    }

    private val RANGE = Regex("bytes=(\\d*)-(\\d*)")
}
