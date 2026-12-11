/**
 * SACD Ripper - https://github.com/sacd-ripper/
 *
 * Copyright (c) 2010-2015 by respective authors.
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 *
 */

/*
  This software is provided 'as-is', without any express or implied
  warranty.  In no event will the author be held liable for any damages
  arising from the use of this software.

  Permission is granted to anyone to use this software for any purpose,
  including commercial applications, and to alter it and redistribute it
  freely, subject to the following restrictions:

  1. The origin of this software must not be misrepresented; you must not
     claim that you wrote the original software. If you use this software
     in a product, an acknowledgment in the product documentation would be
     appreciated but is not required.
  2. Altered source versions must be plainly marked as such, and must not be
     misrepresented as being the original software.
  3. This notice may not be removed or altered from any source distribution.

  Mark Adler
  madler@alumni.caltech.edu
 */

/* Android player adaptation: each reader owns its workers, writer and frame slots. */
#include <limits.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "dst_decoder.h"
#include "dst_fram.h"
#include "dst_init.h"

#define MAX_DST_FRAME_BYTES (64 * 1024)

typedef struct {
    size_t input_size;
    int ready, error;
    uint8_t input[MAX_DST_FRAME_BYTES];
    uint8_t output[];
} frame_slot_t;

typedef struct {
    dst_decoder_t *owner;
    ebunch codec;
} decode_worker_t;

struct dst_decoder_s {
    int channels;
    size_t output_size;
    frame_decoded_callback_t decoded;
    frame_error_callback_t error;
    void *userdata;

    pthread_t writer, *workers;
    size_t worker_count, worker_limit;
    pthread_mutex_t mutex;
    pthread_cond_t work, progress;
    int closing;
    /* A slot stays owned from submit through completion of the writer callback. */
    frame_slot_t **slots;
    size_t capacity;
    uint64_t submitted, claimed, delivered;
};

static void *decode_thread(void *arg)
{
    decode_worker_t *worker = arg;
    dst_decoder_t *d = worker->owner;
    pthread_mutex_lock(&d->mutex);
    for (;;) {
        while (d->claimed == d->submitted && !d->closing)
            pthread_cond_wait(&d->work, &d->mutex);
        if (d->claimed == d->submitted) break;
        uint64_t seq = d->claimed++;
        frame_slot_t *slot = d->slots[seq % d->capacity];
        pthread_mutex_unlock(&d->mutex);

        slot->error = DST_FramDSTDecode(slot->input, slot->output, (int)slot->input_size,
                                        (int)(seq & INT_MAX), &worker->codec);
        pthread_mutex_lock(&d->mutex);
        slot->ready = 1;
        if (seq == d->delivered) pthread_cond_broadcast(&d->progress);
    }
    pthread_mutex_unlock(&d->mutex);
    DST_CloseDecoder(&worker->codec);
    free(worker);
    return NULL;
}

static void *write_thread(void *arg)
{
    dst_decoder_t *d = arg;
    pthread_mutex_lock(&d->mutex);
    for (;;) {
        if (d->closing && d->delivered == d->submitted) break;
        frame_slot_t *slot = d->slots[d->delivered % d->capacity];
        if (!slot || !slot->ready) {
            pthread_cond_wait(&d->progress, &d->mutex);
            continue;
        }
        int frame_number = (int)(d->delivered & INT_MAX);
        pthread_mutex_unlock(&d->mutex);
        if (slot->error && d->error)
            d->error(frame_number, slot->error, DST_GetErrorMessage(slot->error), d->userdata);
        d->decoded(slot->output, d->output_size, d->userdata);
        pthread_mutex_lock(&d->mutex);
        slot->ready = 0;
        ++d->delivered;
        pthread_cond_broadcast(&d->progress);
    }
    pthread_mutex_unlock(&d->mutex);
    return NULL;
}

static int start_worker(dst_decoder_t *d)
{
    decode_worker_t *worker = malloc(sizeof(*worker));
    if (!worker) return -1;
    worker->owner = d;
    if (DST_InitDecoder(&worker->codec, d->channels, 64) != 0) {
        free(worker);
        return -1;
    }
    if (pthread_create(&d->workers[d->worker_count], NULL, decode_thread, worker) != 0) {
        DST_CloseDecoder(&worker->codec);
        free(worker);
        return -1;
    }
    ++d->worker_count;
    return 0;
}

dst_decoder_t *dst_decoder_create(int channels, frame_decoded_callback_t decoded,
                                  frame_error_callback_t error, void *userdata)
{
    if (channels < 1 || channels > MAX_CHANNELS || !decoded) return NULL;
    dst_decoder_t *d = calloc(1, sizeof(*d));
    if (!d) return NULL;
    d->channels = channels;
    d->output_size = (MAX_DSDBITS_INFRAME / 8) * channels;
    d->decoded = decoded;
    d->error = error;
    d->userdata = userdata;
    long cpus = sysconf(_SC_NPROCESSORS_ONLN);
    d->worker_limit = cpus > 0 ? (size_t)cpus : 1;
    d->capacity = 2 * d->worker_limit + 2;
    d->workers = calloc(d->worker_limit, sizeof(*d->workers));
    d->slots = calloc(d->capacity, sizeof(*d->slots));
    if (!d->workers || !d->slots || pthread_mutex_init(&d->mutex, NULL) != 0) goto fail;
    if (pthread_cond_init(&d->work, NULL) != 0) goto fail_mutex;
    if (pthread_cond_init(&d->progress, NULL) != 0) goto fail_work;
    if (pthread_create(&d->writer, NULL, write_thread, d) == 0) return d;
    pthread_cond_destroy(&d->progress);
fail_work:
    pthread_cond_destroy(&d->work);
fail_mutex:
    pthread_mutex_destroy(&d->mutex);
fail:
    free(d->slots);
    free(d->workers);
    free(d);
    return NULL;
}

int dst_decoder_decode(dst_decoder_t *d, uint8_t *data, size_t size)
{
    if (!d || !data || size == 0 || size > MAX_DST_FRAME_BYTES) return -1;
    pthread_mutex_lock(&d->mutex);
    while (d->submitted - d->delivered == d->capacity)
        pthread_cond_wait(&d->progress, &d->mutex);
    size_t index = d->submitted % d->capacity;
    if (!d->slots[index]) d->slots[index] = calloc(1, sizeof(frame_slot_t) + d->output_size);
    frame_slot_t *slot = d->slots[index];
    if (!slot) goto fail;
    if (d->worker_count < d->worker_limit && d->submitted - d->delivered >= d->worker_count) {
        if (start_worker(d) != 0) {
            if (!d->worker_count) goto fail;
            d->worker_limit = d->worker_count; /* existing workers can drain the queue */
        }
    }
    memcpy(slot->input, data, size);
    slot->input_size = size;
    ++d->submitted;
    pthread_cond_signal(&d->work);
    pthread_mutex_unlock(&d->mutex);
    return 0;
fail:
    pthread_mutex_unlock(&d->mutex);
    return -1;
}

void dst_decoder_destroy(dst_decoder_t *d)
{
    if (!d) return;
    pthread_mutex_lock(&d->mutex);
    d->closing = 1;
    pthread_cond_broadcast(&d->work);
    pthread_cond_broadcast(&d->progress);
    pthread_mutex_unlock(&d->mutex);
    for (size_t i = 0; i < d->worker_count; ++i) pthread_join(d->workers[i], NULL);
    pthread_join(d->writer, NULL);
    pthread_cond_destroy(&d->progress);
    pthread_cond_destroy(&d->work);
    pthread_mutex_destroy(&d->mutex);
    for (size_t i = 0; i < d->capacity; ++i) free(d->slots[i]);
    free(d->slots);
    free(d->workers);
    free(d);
}
