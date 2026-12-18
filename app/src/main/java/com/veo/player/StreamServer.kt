package com.veo.player

import android.net.Uri
import com.frostwire.jlibtorrent.Priority
import com.frostwire.jlibtorrent.TorrentHandle
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Minimal localhost HTTP server with Range support that serves a file while it is still
 * downloading. A read blocks until the needed piece is present and gives that piece and the
 * next few a deadline, so seeking in the player re-prioritises the download.
 */
class StreamServer(
    private val handle: TorrentHandle,
    private val media: Media,
    /** Says what the reader is waiting for, so a jump forward is not a frozen picture. */
    private val onStatus: (String) -> Unit = {},
) {

    /** The streamed file's position inside the torrent's piece space. */
    data class Media(val file: File, val offset: Long, val size: Long, val pieceLength: Long) {
        fun pieceAt(filePos: Long) = ((offset + filePos) / pieceLength).toInt()
        val firstPiece get() = pieceAt(0)
        val lastPiece get() = pieceAt(size - 1)
        /** End (exclusive, file-relative) of the given piece. */
        fun pieceEnd(piece: Int) = (piece + 1) * pieceLength - offset
    }

    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    @Volatile private var closed = false
    /** Where each open connection is reading (file-relative bytes). */
    private val positions = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val nextId = java.util.concurrent.atomic.AtomicLong()
    /**
     * The connection the player is reading from now: the newest to start reading. The player reads through one
     * connection at a time and opens a new one for every jump (the index at the end, the place a film resumes at, a
     * seek), and the one it left can stay here a long while, blocked in [awaitPiece] on a piece nobody wants any more.
     * Only the current connection steers the download. It used to be the one nearest the start: after a resume that was
     * the abandoned read of the opening, so the window ahead of it - the film's first minutes - was downloaded before the
     * piece the picture was waiting for, and the film could stop soon after it began.
     */
    @Volatile private var current = 0L

    val url: String get() = "http://127.0.0.1:${socket.localPort}/${Uri.encode(media.file.name)}"

    fun start() {
        // A second thread keeps the swarm working AHEAD of the reader, not after it has stalled (keepAhead).
        Thread({
            while (!closed) {
                runCatching { keepAhead() }
                try { Thread.sleep(AHEAD_EVERY_MS) } catch (_: InterruptedException) { break }
            }
        }, "stream-ahead").start()
        Thread({
            while (!closed) {
                val client = try { socket.accept() } catch (e: IOException) { break }
                Thread { serve(client) }.start()
            }
        }, "stream-server").start()
    }

    fun stop() {
        closed = true
        runCatching { socket.close() }
    }

    private fun serve(client: Socket) {
        var raf: RandomAccessFile? = null
        val id = nextId.incrementAndGet()
        try {
            client.use { s ->
                val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val requestLine = reader.readLine() ?: return
                var start = 0L
                var end = media.size - 1
                var partial = false
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        val m = RANGE.find(line) ?: continue
                        val (a, b) = m.destructured
                        if (a.isNotEmpty()) {
                            start = a.toLong()
                            if (b.isNotEmpty()) end = minOf(b.toLong(), media.size - 1)
                        } else if (b.isNotEmpty()) {
                            start = maxOf(0L, media.size - b.toLong())
                        }
                        partial = true
                    }
                }

                val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
                if (start >= media.size || start > end) {
                    out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${media.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val header = buildString {
                    append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                    append("Content-Type: ${mimeType(media.file.name)}\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: ${end - start + 1}\r\n")
                    if (partial) append("Content-Range: bytes $start-$end/${media.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                out.flush()                      // the player learns the file's shape now, not after 64 KB
                if (requestLine.startsWith("HEAD")) { out.flush(); return }

                val buf = ByteArray(64 * 1024)
                var pos = start
                current = id
                while (pos <= end) {
                    positions[id] = pos
                    val piece = media.pieceAt(pos)
                    awaitPiece(piece, id)
                    val file = raf ?: RandomAccessFile(media.file, "r").also { raf = it }
                    val chunkEnd = minOf(end + 1, media.pieceEnd(piece))
                    file.seek(pos)
                    while (pos < chunkEnd) {
                        val n = file.read(buf, 0, minOf(buf.size.toLong(), chunkEnd - pos).toInt())
                        if (n < 0) throw EOFException()
                        out.write(buf, 0, n)
                        pos += n
                    }
                }
                out.flush()
            }
        } catch (_: IOException) {
            // Player closed the connection (seek / exit) or the stream was stopped.
        } catch (_: RuntimeException) {
            // The torrent was removed under a read that was waiting for a piece ("invalid torrent handle"):
            // that ends this connection, it must not take the app down with it.
        } catch (_: InterruptedException) {
        } finally {
            positions.remove(id)
            runCatching { raf?.close() }
        }
    }

    /**
     * The window ahead of the reader, kept wanted: the pieces from the reader's place on, [WINDOW_BYTES] of them (never
     * fewer than a few seconds' worth on a fast stream, nor more than the memory of a small box can be asked to track),
     * each with a deadline a little later than the one before, renewed every pass - so the nearest is always the most
     * urgent and the swarm's peers are pointed at the pieces the picture will need next, before the reader arrives at them
     * and stops. (Before, only a reader that had already stalled asked for anything: the film played until the swarm ran
     * out of what it had queued, then froze while the next pieces were found.)
     *
     * What the reader has left behind - a jump away, a skip over a few pieces - is let go: no deadline, and the film's own
     * priority back. libtorrent keeps a deadline until its piece is in, and one already past is the most urgent of all,
     * so a window left behind was downloaded before the one the reader was in.
     */
    private fun keepAhead() {
        val at = positions[current] ?: return
        val head = media.pieceAt(at)
        val count = (WINDOW_BYTES / media.pieceLength).toInt().coerceIn(MIN_WINDOW_PIECES, MAX_WINDOW_PIECES)
        val until = minOf(head + count, media.lastPiece + 1)
        for (p in windowFrom until windowTo) {
            if (p in head until until || handle.havePiece(p)) continue
            handle.resetPieceDeadline(p)
            runCatching { handle.piecePriority(p, TorrentEngine.RESTORE) }
        }
        windowFrom = head
        windowTo = until
        var rank = 0
        var gap = until                      // the first piece of the window that is not in yet
        for (p in head until until) {
            if (handle.havePiece(p)) continue
            if (rank == 0) gap = p
            handle.setPieceDeadline(p, 400 + rank * 150)
            if (rank < 6) runCatching { handle.piecePriority(p, Priority.SEVEN) }
            rank++
        }
        // The window is in: the rest of the film comes at the storage's pace. Less than half of it in front of the
        // reader - a jump, a film whose own rate is above the pace - and the swarm is given its head again.
        if (gap == until) pace(true) else if (gap - head < (until - head) / 2) pace(false)
    }

    /**
     * The film's rate of arrival, held down once nothing is urgent (#529). The whole film is wanted as soon as its start
     * is in, and a good swarm delivers it faster than a small box's storage writes: 9 MB/s was measured arriving on a box
     * that writes 6. The storage then served nothing else - the system waited 17 seconds for a write of a few kilobytes,
     * and the whole device stopped answering the remote while the film went on downloading. [PACED_BYTES_PER_SEC] is under
     * what such storage writes and far above what a film plays at, so the film still fills on ahead of the viewer. The
     * limit is this torrent's own, and goes with it.
     */
    private fun pace(on: Boolean) {
        if (on == paced) return
        paced = on
        runCatching { handle.setDownloadLimit(if (on) PACED_BYTES_PER_SEC else 0) }
    }
    @Volatile private var paced = false

    /** The pieces [keepAhead] gave deadlines to on its last pass (from, until exclusive). Its thread alone uses them. */
    private var windowFrom = 0
    private var windowTo = 0

    /** The piece the reader last asked for: anything far from it is a jump, not a read. */
    @Volatile private var atPiece = -1

    /**
     * Blocks until [piece] is downloaded, having asked for it and the window after it first.
     *
     * A jump is what makes streaming a torrent feel slow: after the opening minutes the whole file is
     * wanted equally, so the swarm hands out pieces from everywhere and the ones under the playhead
     * arrive last. Every jump therefore cancels the old queue and puts the pieces at the new position
     * at the top of it - the same trick that gets the first minutes in quickly.
     *
     * Only the [current] connection asks for anything: one the player has left just waits, or its wait would
     * look like a jump back and cancel the reader's queue.
     */
    private fun awaitPiece(piece: Int, id: Long) {
        val steering = id == current
        if (handle.havePiece(piece)) { if (steering) atPiece = piece; return }
        val jumped = steering && (piece < atPiece || piece > atPiece + READ_AHEAD_PIECES)
        if (steering) {
            atPiece = piece
            if (jumped) { runCatching { handle.clearPieceDeadlines() }; pace(false) }   // a jump waits for nothing
            for (i in 0 until READ_AHEAD_PIECES) {
                val p = piece + i
                if (p > media.lastPiece || handle.havePiece(p)) continue
                runCatching { handle.piecePriority(p, if (i < 4) Priority.SEVEN else Priority.SIX) }
                handle.setPieceDeadline(p, i * 200)
            }
        }
        val began = System.currentTimeMillis()
        var told = 0L
        try {
            while (!handle.havePiece(piece)) {
                if (closed) throw IOException("stream stopped")
                /* A wait long enough to be noticed says so, and says how the pieces are coming in -
                   once a second, and only from the read that is still wanted. Ten times a second kept
                   re-arming the page's own delay (js/ui/torrent.js holds a message back for 900ms), so
                   the card never appeared while the wait was on; and an abandoned read went on talking
                   over the one that replaced it. */
                val now = System.currentTimeMillis()
                if (now - began > 700 && now - told > 1000 && id == current && piece == atPiece) {
                    told = now
                    val st = handle.status()
                    onStatus("""{"p":"seek","kbs":${st.downloadRate() / 1024},"peers":${st.numPeers()}}""")
                }
                Thread.sleep(100)
            }
        } finally {
            // However the wait ends - the piece arrives, the viewer leaves, the socket closes - what was
            // said about it goes away with it. The clear used to sit after the throw, so leaving a film
            // in the middle left "fetching this part…" on the page behind it.
            if (told > 0L) onStatus("")
        }
    }

    private fun mimeType(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        else -> "application/octet-stream"
    }

    private companion object {
        val RANGE = Regex("bytes=(\\d*)-(\\d*)")
        const val READ_AHEAD_PIECES = 12
        const val WINDOW_BYTES = 64L * 1024 * 1024
        const val MIN_WINDOW_PIECES = 16
        const val MAX_WINDOW_PIECES = 96
        const val AHEAD_EVERY_MS = 500L
        const val PACED_BYTES_PER_SEC = 3 * 1024 * 1024
    }
}
