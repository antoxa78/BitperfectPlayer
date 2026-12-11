/* Linux host, from app/src/main/cpp (bash):
 * d=third_party/sacd/libdstdec
 * cc -g -fsanitize=address,undefined -I$d ../../test/cpp/dst_decoder_test.c \
 *   $d/{dst_decoder,dst_init,dst_fram,dst_ac,dst_data,unpack_dst,ccp_calc}.c \
 *   -Wl,--wrap=malloc,--wrap=calloc,--wrap=pthread_create,--wrap=sysconf \
 *   -pthread -o /tmp/dst_decoder_test && /tmp/dst_decoder_test
 */
#include "dst_decoder.h"
#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

/* Inject failures only in the submitting thread. */
static _Thread_local int call_count, fail_at;
static int fail_call(void) { return ++call_count == fail_at; }
void *__real_malloc(size_t size);
void *__wrap_malloc(size_t size) { return fail_call() ? NULL : __real_malloc(size); }
void *__real_calloc(size_t count, size_t size);
void *__wrap_calloc(size_t count, size_t size)
{
    return fail_call() ? NULL : __real_calloc(count, size);
}
int __real_pthread_create(pthread_t *, const pthread_attr_t *, void *(*)(void *), void *);
int __wrap_pthread_create(pthread_t *id, const pthread_attr_t *attr, void *(*fn)(void *), void *arg)
{
    return fail_call() ? EAGAIN : __real_pthread_create(id, attr, fn, arg);
}
long __real_sysconf(int key);
long __wrap_sysconf(int key) { return key == _SC_NPROCESSORS_ONLN ? 2 : __real_sysconf(key); }

enum { FRAME_BYTES = 4704 * 2 };
typedef struct {
    int frames;
    uint8_t first;
    pthread_barrier_t *gate;
} capture_t;

static void capture(uint8_t *bytes, size_t size, void *arg)
{
    capture_t *c = arg;
    if (c->gate && !c->frames) {
        pthread_barrier_wait(c->gate); /* tell main this writer is inside its callback */
        pthread_barrier_wait(c->gate);
    }
    assert(size == FRAME_BYTES);
    uint8_t expected = c->first + c->frames;
    for (size_t i = 0; i < size; ++i) assert(bytes[i] == expected);
    ++c->frames;
}

static int submit(dst_decoder_t *d, uint8_t marker)
{
    /* Valid DST frame carrying uncoded DSD. Each frame has a distinct payload. */
    uint8_t frame[1 + FRAME_BYTES] = {0};
    memset(frame + 1, marker, FRAME_BYTES);
    return dst_decoder_decode(d, frame, sizeof(frame));
}

static void independent_readers(void)
{
    pthread_barrier_t gate;
    assert(pthread_barrier_init(&gate, NULL, 2) == 0);
    capture_t a = {.first = 8}, b = {.first = 120, .gate = &gate};
    dst_decoder_t *left = dst_decoder_create(2, capture, NULL, &a);
    dst_decoder_t *right = dst_decoder_create(2, capture, NULL, &b);
    assert(left && right && submit(right, b.first) == 0);
    pthread_barrier_wait(&gate);
    for (int i = 0; i < 64; ++i) assert(submit(left, a.first + i) == 0);
    dst_decoder_destroy(left); /* must finish even though B's writer is blocked */
    assert(a.frames == 64);
    pthread_barrier_wait(&gate);
    for (int i = 1; i < 64; ++i) assert(submit(right, b.first + i) == 0);
    dst_decoder_destroy(right);
    assert(b.frames == 64);
    pthread_barrier_destroy(&gate);
}

static int one_frame(int failure)
{
    capture_t c = {0};
    call_count = 0;
    fail_at = failure;
    dst_decoder_t *d = dst_decoder_create(2, capture, NULL, &c);
    int accepted = d && submit(d, 0) == 0;
    int calls = call_count;
    fail_at = calls + 1; /* close must not allocate or start any threads */
    dst_decoder_destroy(d);
    assert(call_count == calls && c.frames == accepted);
    assert(accepted == (failure == 0));
    fail_at = 0;
    return calls;
}

int main(void)
{
    alarm(30);
    independent_readers();
    int calls = one_frame(0);
    for (int i = 1; i <= calls; ++i) one_frame(i);
    return 0;
}
