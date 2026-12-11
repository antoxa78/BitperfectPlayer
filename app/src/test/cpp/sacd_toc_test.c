/* Linux host regression test. From app/src/main/cpp:
 * d=third_party/sacd
 * cc -fsanitize=address,undefined -g -I$d/libsacd -I$d/libcommon \
 *   ../../test/cpp/sacd_toc_test.c $d/libsacd/scarletbook{,_read}.c \
 *   bridge/charset_android.c -o /tmp/sacd_toc_test && /tmp/sacd_toc_test
 */
#include <arpa/inet.h>
#include <assert.h>
#include <string.h>
#include "logging.h"
#include "scarletbook_read.h"

static log_module_info_t silent;
log_module_info_t *lm_main = &silent;
void log_print(const char *format, ...) { (void)format; }

enum { STEREO = 600, PRIMARY = 700, BACKUP = 800, MULTI_SECTORS = 7 };
static uint8_t master[MASTER_TOC_LEN * SACD_LSN_SIZE];
static uint8_t stereo[5 * SACD_LSN_SIZE];
static uint8_t multi[MULTI_SECTORS * SACD_LSN_SIZE];
static unsigned master_blocks, primary_blocks, backup_reads;

uint32_t sacd_get_total_sectors(sacd_reader_t *reader) { (void)reader; return 1000; }

uint32_t sacd_read_block_raw(sacd_reader_t *reader, uint32_t pos, uint32_t n, uint8_t *out)
{
    (void)reader;
    const uint8_t *src;
    switch (pos) {
    case START_OF_MASTER_TOC: assert(n == MASTER_TOC_LEN); src = master; n = master_blocks; break;
    case STEREO: assert(n == 5); src = stereo; break;
    case PRIMARY: assert(n == MULTI_SECTORS); src = multi; n = primary_blocks; break;
    case BACKUP: assert(n == MULTI_SECTORS); src = multi; ++backup_reads; break;
    default: assert(0); return 0;
    }
    memcpy(out, src, n * SACD_LSN_SIZE);
    return n;
}

static void make_area(uint8_t *data, int channels, uint16_t sectors)
{
    area_toc_t *area = (area_toc_t *)data;
    memcpy(area->id, channels == 2 ? "TWOCHTOC" : "MULCHTOC", 8);
    area->size = htons(sectors);
    area->track_count = 1;
    area->channel_count = channels;
    memcpy(data + SACD_LSN_SIZE, "SACDTRL1", 8);
    memcpy(data + 2 * SACD_LSN_SIZE, "SACDTRL2", 8);
    memcpy(data + 3 * SACD_LSN_SIZE, "SACD_IGL", 8);
}

static void check_album(unsigned expected_backup_reads)
{
    backup_reads = 0;
    scarletbook_handle_t *album = scarletbook_open(NULL);  /* fake reader above */
    assert(album && album->twoch_area_idx == 0 && album->mulch_area_idx == 1);
    assert(album->area_count == 2 && album->area[1].area_toc->channel_count == 6);
    assert(!strcmp(album->area[1].area_track_text[0].track_type_title, "Test title"));
    assert(backup_reads == expected_backup_reads);
    scarletbook_close(album);
}

static void count_frame(scarletbook_handle_t *album, uint8_t *data, size_t length, void *user)
{
    (void)album;
    assert(length == SACD_LSN_SIZE - 7 && data[0] == 12 && data[length - 1] == 34);
    (*(int *)user)++;
}

static void check_audio_sector(void)
{
    scarletbook_handle_t *album = scarletbook_open(NULL);
    assert(album);
    uint8_t sector[SACD_LSN_SIZE] = {0};
    /* One DST packet, one frame header, payload ending exactly at sector end. */
    sector[0] = (1 << 5) | (1 << 2) | 1;
    uint16_t length = sizeof(sector) - 7;
    sector[1] = 0x80 | (DATA_TYPE_AUDIO << 3) | (length >> 8);
    sector[2] = (uint8_t)length;
    sector[6] = 1 << 2; /* one sector in frame */
    sector[7] = 12;
    sector[sizeof(sector) - 1] = 34;
    int frames = 0;
    scarletbook_frame_init(album);
    assert(scarletbook_process_frames(album, sector, 1, 1, count_frame, &frames) == 1);
    assert(frames == 1);
    scarletbook_close(album);
}

int main(void)
{
    master_toc_t *toc = (master_toc_t *)master;
    memcpy(toc->id, "SACDMTOC", 8);
    for (int i = 1; i <= MAX_LANGUAGE_COUNT; i++)
        memcpy(master + i * SACD_LSN_SIZE, "SACDText", 8);
    memcpy(master + (MASTER_TOC_LEN - 1) * SACD_LSN_SIZE, "SACD_Man", 8);
    master_blocks = MASTER_TOC_LEN;
    toc->area_1_toc_size = htons(5);
    toc->area_1_toc_1_start = htonl(STEREO);
    toc->area_2_toc_size = htons(MULTI_SECTORS);
    toc->area_2_toc_1_start = htonl(PRIMARY);
    toc->area_2_toc_2_start = htonl(BACKUP);
    make_area(stereo, 2, 5);
    make_area(multi, 6, MULTI_SECTORS);

    ((area_toc_t *)multi)->track_text_offset = htons(5);
    uint8_t *text = multi + 5 * SACD_LSN_SIZE;
    memcpy(text, "SACDTTxt", 8);
    ((Track_Text_Item_Ptr *)text)->track_text_position[0] = htons(SACD_LSN_SIZE);
    uint8_t *item = text + SACD_LSN_SIZE;
    item[0] = 1;
    item[4] = TRACK_TYPE_TITLE;
    item[5] = 0x20;
    strcpy((char *)item + 6, "Test title");

    primary_blocks = MULTI_SECTORS;
    check_album(0);
    primary_blocks = 1;
    check_album(1);
    toc->area_2_toc_1_start = 0;
    check_album(1);
    check_audio_sector();

    /* Missing track list after allocating the area description: keep the good area. */
    area_toc_t *area = (area_toc_t *)multi;
    area->area_description_offset = htons(1000);
    strcpy((char *)multi + 1000, "Multichannel");
    memset(multi + SACD_LSN_SIZE, 0, 8);
    scarletbook_handle_t *album = scarletbook_open(NULL);
    assert(album && album->twoch_area_idx == 0 && album->mulch_area_idx == -1);
    scarletbook_close(album);

    master_blocks--;
    assert(scarletbook_open(NULL) == NULL);
    return 0;
}
