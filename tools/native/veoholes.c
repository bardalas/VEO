/* The one thing the film's sliding window needs that Java cannot do (#529): give a stretch of a file back to the
   storage while the file keeps its length (a hole). Built by tools/native/build.sh into app/src/.../jniLibs. */
#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include <jni.h>
#include <fcntl.h>
#include <errno.h>
#include <linux/falloc.h>

JNIEXPORT jint JNICALL Java_com_veo_player_Holes_punch(JNIEnv *env, jclass cls, jint fd, jlong offset, jlong length) {
    (void) env; (void) cls;
    return fallocate64(fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, (off64_t) offset, (off64_t) length) == 0 ? 0 : -errno;
}
