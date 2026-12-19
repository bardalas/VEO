package com.veo.player

import android.content.Context
import com.frostwire.jlibtorrent.AnnounceEntry
import com.frostwire.jlibtorrent.Priority
import com.frostwire.jlibtorrent.SettingsPack
import com.frostwire.jlibtorrent.swig.settings_pack
import org.json.JSONObject
import com.frostwire.jlibtorrent.SessionManager
import com.frostwire.jlibtorrent.Sha1Hash
import com.frostwire.jlibtorrent.TorrentFlags
import com.frostwire.jlibtorrent.TorrentHandle
import com.frostwire.jlibtorrent.TorrentInfo
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Streams one file of a torrent: fetches metadata (DHT + trackers), downloads the file
 * sequentially with the start prioritised, and serves it over a local HTTP server
 * ([StreamServer]) so playback starts after a few MB instead of after the whole download.
 */
object TorrentEngine {
    private val session = SessionManager()
    @Volatile private var started = false
    /** Bumped on every new request so a superseded request stops quietly. */
    private val generation = AtomicInteger()

    private var currentHash: Sha1Hash? = null
    private var currentDir: File? = null
    private var server: StreamServer? = null

    /**
     * Bytes buffered from the start of the file before the player opens. Just the container header and the
     * first frames: [StreamServer] blocks every later read until its piece arrives, and the player's own
     * read timeout is two minutes, so opening early only moves the waiting into the player.
     */
    // The piece under the start is what playback cannot begin without; everything after it arrives while
    // it is already playing. A larger buffer here is a longer black screen, not a smoother film.
    private const val START_BUFFER_BYTES = 512L * 1024
    private const val BIG_PIECE = 4L * 1024 * 1024
    /**
     * What the film is wanted at once its start is in: below the top on purpose. libtorrent's picker hands out
     * top-priority pieces first and in an order of its own (rarest first), and goes down the file in order - which is
     * what SEQUENTIAL_DOWNLOAD means - only below the top. With the whole film at the top it downloaded in no order at
     * all. The top is left to the pieces just ahead of the reader (StreamServer's deadlines put them there, and give
     * this back to the ones the reader leaves).
     */
    internal val RESTORE = Priority.FOUR

    private val PUBLIC_TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://tracker.dler.org:6969/announce",
    )

    /**
     * How much of a film this device can hold while it plays: what is free where films are kept, less what Android itself
     * must keep free ([SPACE_RESERVE]: below it the system starts deleting apps' caches - this film among them - and
     * slows to a crawl). A film larger than that still plays: only a stretch of it is kept, and moves with the viewer
     * (StreamServer.slide) - never less than [LEAST_KEPT], which is what a player needs in front of it.
     */
    private fun room(context: Context): Long =
        (File(context.cacheDir, "torrents").apply { mkdirs() }.usableSpace - SPACE_RESERVE).coerceAtLeast(LEAST_KEPT)
    private const val SPACE_RESERVE = 500L * 1024 * 1024
    private const val LEAST_KEPT = 192L * 1024 * 1024

    /**
     * Whether other people are given pieces of this film. Not once a piece was given back to the storage (StreamServer
     * calls this then): libtorrent goes on believing it has it, and would answer a request for it with a stretch of
     * nothing - which the peer finds out, and then refuses this device as a liar, for downloading as well. Until then it
     * shares like any film, so the start - where a peer that is given something gives back - is not slowed down.
     */
    internal fun sharing(on: Boolean) {
        val now = session.settings()
        if (slots < 0) { slots = now.getInteger(SLOTS); fast = now.getInteger(FAST) }
        session.applySettings(SettingsPack().setInteger(SLOTS, if (on) slots else 0).setInteger(FAST, if (on) fast else 0))
    }
    private val SLOTS = settings_pack.int_types.unchoke_slots_limit.swigValue()
    private val FAST = settings_pack.int_types.allowed_fast_set_size.swigValue()
    private var slots = -1
    private var fast = 0

    /** Call at app start: clears old downloads and bootstraps DHT so the first stream starts faster. */
    fun warmUp(context: Context) {
        Thread {
            runCatching {
                File(context.filesDir, "torrents").deleteRecursively() // v0.5.x download location
                File(context.cacheDir, "torrents").deleteRecursively()
                ensureStarted()
            }
        }.start()
    }

    @Synchronized private fun ensureStarted() {
        if (!started) {
            session.start()
            // Peers are what a stream waits for: ask every tracker of every tier (not just the first that
            // answers) and open connections faster than the defaults do.
            session.applySettings(
                SettingsPack()
                    .setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
                    .setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
                    .setInteger(settings_pack.int_types.connection_speed.swigValue(), 200)
                    // a film kept in part is checked again when the viewer goes back past what is kept (StreamServer.restore):
                    // two threads hash it, on boxes whose four cores have nothing else to do while the picture waits
                    .setInteger(settings_pack.int_types.hashing_threads.swigValue(), 2)
                    .setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), 100)
                    .setInteger(settings_pack.int_types.connections_limit.swigValue(), 400)
                    // A slow peer is given up on sooner and its request handed to another; a longer queue keeps a fast peer busy.
                    // A block left with a slow peer is what the picture waits for (#534): 10s of it was measured, again and
                    // again, while the pieces around it poured in.
                    .setInteger(settings_pack.int_types.request_timeout.swigValue(), 3)
                    .setInteger(settings_pack.int_types.piece_timeout.swigValue(), 3)
                    .setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 1000)
                    // Every piece wanted can be in for a moment - the opening while the rest waits, a film kept in part, a
                    // focus on a few pieces - and a torrent with nothing left to want is finished, and drops every seed it is
                    // connected to: most of a film's swarm. Measured: 22 peers to 3, then nothing at all for a minute (#534).
                    .setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false)
            )
            started = true
        }
    }

    /** Status for the page: JSON the page words itself (it owns the language), errors as "e:<code>". */
    private fun status(vararg pairs: Pair<String, Any>) = JSONObject(mapOf(*pairs)).toString()

    fun stream(
        context: Context,
        infoHash: String,
        fileIdx: Int,
        sources: List<String>,
        onStatus: (String) -> Unit,
        onFileSelected: (String) -> Unit,
        onReady: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val gen = generation.incrementAndGet()
        fun superseded() = gen != generation.get()
        Thread {
            try {
                ensureStarted()
                stopCurrent()
                waitForDht(::superseded, onStatus)
                if (superseded()) return@Thread

                // The magnet is added to the session once and kept: fetching the details separately and
                // then starting the download would throw away every peer just found and look for them all
                // over again - which is most of the wait before a film starts.
                onStatus(status("p" to "meta"))
                val saveDir = File(context.cacheDir, "torrents/$infoHash").apply { mkdirs() }
                session.download(buildMagnet(infoHash, sources), saveDir, TorrentFlags.SEQUENTIAL_DOWNLOAD)
                val hash = Sha1Hash(infoHash)
                val handle = waitForHandle(hash)
                handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                trackersOf(sources).forEach { handle.addTracker(AnnounceEntry(it)) }
                handle.forceReannounce()
                synchronized(this) { currentHash = hash; currentDir = saveDir }

                // what is in the torrent is known a moment after the first peer answers
                val ti = waitForMetadata(handle, ::superseded, onStatus) ?: return@Thread
                if (ti.numFiles() <= 0) throw IllegalStateException("e:empty")
                val idx = if (fileIdx in 0 until ti.numFiles()) fileIdx else largestVideoFile(ti)
                // The add-on's stream label can describe a whole season pack. Subtitle matching needs
                // the exact episode file the torrent actually selected, and metadata gives us that here
                // while the opening pieces are still buffering.
                onFileSelected(ti.files().filePath(idx))
                val priorities = Priority.array(Priority.IGNORE, ti.numFiles())
                priorities[idx] = Priority.SEVEN
                handle.prioritizeFiles(priorities)
                awaitFilePriorities(handle, priorities, ::superseded)

                val media = StreamServer.Media(
                    file = File(saveDir, ti.files().filePath(idx)),
                    offset = ti.files().fileOffset(idx),
                    size = ti.files().fileSize(idx),
                    pieceLength = ti.pieceLength().toLong(),
                )
                // A film the device has no room for is kept in part: it used to be wanted whole all the same, and filled
                // the device while it played (#529). 0 is a film that fits, kept whole as ever.
                val keep = room(context).takeIf { it < media.size && Holes.ok } ?: 0L
                sharing(true)
                bufferStart(handle, media, ti.numPieces(), keep, ::superseded, onStatus)
                if (superseded()) return@Thread

                val srv = StreamServer(handle, media, keep, onStatus).also { it.start() }
                synchronized(this) { server = srv }
                onStatus("")
                onReady(srv.url)
            } catch (t: Throwable) {
                if (!superseded()) onError(t.message ?: t.javaClass.simpleName)
            }
        }.start()
    }

    /** Stops the active stream, removes the torrent and deletes its data. One stop at a time: the player
     *  lets go of an episode as the next one is being started, and the new stream's own stop (the first
     *  thing [stream] does) waits here until the old files are gone - it may be the same torrent. */
    private val stopping = Any()
    /** The player jumped: the reads still waiting for a piece are let go of (see [StreamServer.letGo]). */
    fun letGo() { synchronized(this) { server }?.letGo() }

    fun stopCurrent() = synchronized(stopping) {
        val (srv, hash, dir) = synchronized(this) {
            Triple(server, currentHash, currentDir).also { server = null; currentHash = null; currentDir = null }
        }
        srv?.stop()
        hash?.let { h -> session.find(h)?.let { session.remove(it) } }
        dir?.deleteRecursively()
        Unit
    }

    /** Cancels a request still fetching info/buffering (e.g. the user backed out). */
    fun cancelPending() { generation.incrementAndGet() }

    private fun trackersOf(sources: List<String>): List<String> =
        (sources.filter { it.startsWith("tracker:") }.map { it.removePrefix("tracker:") } + PUBLIC_TRACKERS).distinct()

    private fun buildMagnet(infoHash: String, sources: List<String>): String = buildString {
        append("magnet:?xt=urn:btih:").append(infoHash)
        trackersOf(sources).forEach { append("&tr=").append(URLEncoder.encode(it, "UTF-8")) }
    }

    /** DHT-only lookups fail if started before the node table is populated; wait briefly for it. */
    private fun waitForDht(superseded: () -> Boolean, onStatus: (String) -> Unit) {
        val deadline = System.currentTimeMillis() + 3_000   // the magnet carries trackers, so DHT is a bonus, not a gate
        while (System.currentTimeMillis() < deadline && !superseded()) {
            val nodes = session.stats().dhtNodes()
            if (nodes >= 5) return
            onStatus(status("p" to "dht", "nodes" to nodes))
            Thread.sleep(500)
        }
    }

    /** The torrent's own details, once a peer has sent them (a magnet carries only its name). */
    private fun waitForMetadata(handle: TorrentHandle, superseded: () -> Boolean, onStatus: (String) -> Unit): TorrentInfo? {
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            if (superseded()) return null
            val st = handle.status()
            if (st.hasMetadata()) return handle.torrentFile() ?: throw IllegalStateException("e:type")
            onStatus(status("p" to "meta", "peers" to st.numPeers()))
            Thread.sleep(200)
        }
        throw IllegalStateException("e:nopeers")
    }

    private fun waitForHandle(hash: Sha1Hash): TorrentHandle {
        repeat(100) {
            session.find(hash)?.let { if (it.isValid) return it }
            Thread.sleep(100)
        }
        throw IllegalStateException("e:start")
    }

    /**
     * File priorities are applied by libtorrent's disk thread, and the pieces follow only when it answers
     * (torrent::on_file_priority): piece priorities set before that answer are overwritten by it. The start's focus
     * often was - and then the whole film was wanted while its first piece was waited for, which came in last.
     */
    private fun awaitFilePriorities(handle: TorrentHandle, want: Array<Priority>, superseded: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && !superseded()) {
            if (handle.filePriorities().contentEquals(want)) return
            Thread.sleep(20)
        }
    }

    /** The film's pieces wanted, at [level], and nothing else in the torrent. Of a film kept only in part ([keep] bytes
     *  of it), the stretch from its start that StreamServer begins with, and its last piece (the index). */
    private fun filmPieces(media: StreamServer.Media, numPieces: Int, level: Priority, keep: Long): Array<Priority> {
        val want = Priority.array(Priority.IGNORE, numPieces)
        val until = if (keep > 0) media.firstPiece + StreamServer.aheadPieces(keep, media.pieceLength) - 1 else media.lastPiece
        for (p in media.firstPiece..minOf(until, media.lastPiece)) want[p] = level
        want[media.lastPiece] = level
        return want
    }

    private fun bufferStart(
        handle: TorrentHandle,
        media: StreamServer.Media,
        numPieces: Int,
        keep: Long,
        superseded: () -> Boolean,
        onStatus: (String) -> Unit
    ) {
        val first = media.firstPiece
        val last = media.pieceAt(minOf(media.size, START_BUFFER_BYTES) - 1)
        // Until the start is in, want nothing else. libtorrent hands each peer a piece of its own, so with the whole
        // file wanted, dozens of slow peers each crawl through a different piece and the first one completes last;
        // with only the first pieces (and the index at the end) wanted, every peer works on those.
        // With big pieces (8 MB) the next two were three times the opening, and took the swarm's first, slow seconds
        // from it: measured, 30s before the first picture, 16s with the opening and the end alone (#544).
        val big = media.pieceLength >= BIG_PIECE
        val focus = Priority.array(Priority.IGNORE, numPieces)
        for (p in first..minOf(last + (if (big) 0 else 2), media.lastPiece)) focus[p] = Priority.SEVEN
        focus[media.lastPiece] = Priority.SEVEN
        handle.prioritizePieces(focus)
        // a piece the focus leaves out: wanted again means the focus was overwritten after all, and it is put back
        val left = (first..media.lastPiece).firstOrNull { focus[it] == Priority.IGNORE } ?: -1
        for (p in first..last) handle.setPieceDeadline(p, 1000 + (p - first) * 100)
        // The end of the file often holds the index (MP4 "moov", MKV's cues) and the player reads it before the first
        // picture. With big pieces the wait is for it too: left to after the opening, it was another 7s of black (#544).
        handle.setPieceDeadline(media.lastPiece, if (big) 1000 else 2000)

        val waited = if (big) ((first..last) + media.lastPiece).distinct() else (first..last).toList()
        val total = waited.size
        val need = total * media.pieceLength
        while (!superseded()) {
            val have = waited.count { handle.havePiece(it) }
            // The start is in: the whole film again - as pieces. The file priorities have not changed, and libtorrent
            // does nothing for an unchanged list, so restoring them left the focus on for the rest of the film.
            if (have == total) { handle.prioritizePieces(filmPieces(media, numPieces, RESTORE, keep)); return }
            if (left >= 0 && handle.piecePriority(left) != Priority.IGNORE) handle.prioritizePieces(focus)
            // How much of the opening itself is in: its pieces, and the blocks of those still arriving (#534). The
            // torrent's whole download used to be shown, and with the end and the next pieces coming at the same time
            // the bar was full while the opening was still missing - ten seconds of it, measured.
            val block = media.pieceLength / maxOf(1, handle.downloadQueue.firstOrNull()?.blocksInPiece() ?: 1)
            val part = handle.downloadQueue.filter { it.pieceIndex() in waited }
                .sumOf { (it.finished() + it.writing()) * block }
            val done = (have * media.pieceLength + part).coerceAtMost(need)
            onStatus(status("p" to "buffer", "peers" to handle.status().numPeers(), "pct" to done * 100 / need))
            Thread.sleep(500)
        }
    }

    private fun largestVideoFile(ti: TorrentInfo): Int {
        val fs = ti.files()
        val videoExt = listOf(".mkv", ".mp4", ".avi", ".webm", ".m4v")
        val all = (0 until ti.numFiles())
        return all.filter { i -> videoExt.any { fs.filePath(i).lowercase().endsWith(it) } }
            .maxByOrNull { fs.fileSize(it) }
            ?: all.maxBy { fs.fileSize(it) }
    }
}
