package com.veo.player

import android.os.ParcelFileDescriptor

/**
 * Giving a stretch of a file back to the storage while the file keeps its length (#529). It is what lets a film larger
 * than the device's free space play: what the viewer has passed is given back, and the file libtorrent writes stays the
 * shape it expects. Java has no call for it, so this is the app's one native function of its own
 * (tools/native/veoholes.c, built by tools/native/build.sh into jniLibs).
 */
internal object Holes {
    /** Whether the function is there at all: a device whose ABI has no build of it keeps films whole, as before. */
    val ok: Boolean = runCatching { System.loadLibrary("veoholes") }.isSuccess

    @JvmStatic private external fun punch(fd: Int, offset: Long, length: Long): Int

    /** Frees [length] bytes at [offset]; false when the storage cannot (it then reads as it did). */
    fun free(file: ParcelFileDescriptor, offset: Long, length: Long): Boolean =
        ok && length > 0 && runCatching { punch(file.fd, offset, length) == 0 }.getOrDefault(false)
}
