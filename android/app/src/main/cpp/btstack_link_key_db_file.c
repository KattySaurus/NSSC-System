#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <pthread.h>
#include <unistd.h>
#include "classic/btstack_link_key_db.h"
#define NSSC_LINK_KEY_SLOTS 16
#define NSSC_LINK_KEY_FILE "btstack-link-keys.bin"
typedef struct { uint8_t address[6]; uint8_t key[16]; uint8_t type; } nssc_key_record_t;
static nssc_key_record_t records[NSSC_LINK_KEY_SLOTS];
static unsigned record_count;
static char database_path[512];
static pthread_mutex_t database_mutex = PTHREAD_MUTEX_INITIALIZER;
void nssc_link_key_db_set_path(const char *directory) {
    if (!directory) return;
    int n = snprintf(database_path, sizeof(database_path), "%s/%s", directory, NSSC_LINK_KEY_FILE);
    if (n < 0 || (size_t)n >= sizeof(database_path)) database_path[0] = 0;
}
static void db_open(void) {
    pthread_mutex_lock(&database_mutex); record_count = 0;
    if (database_path[0]) {
        FILE *file = fopen(database_path, "rb");
        if (file) { nssc_key_record_t item; while (record_count < NSSC_LINK_KEY_SLOTS && fread(&item, sizeof(item), 1, file) == 1) records[record_count++] = item; fclose(file); }
    }
    pthread_mutex_unlock(&database_mutex);
}
static void db_set_local_bd_addr(bd_addr_t address) { (void)address; }
static void db_close(void) {}
static int db_get(bd_addr_t address, link_key_t key, link_key_type_t *type) {
    int found = 0; pthread_mutex_lock(&database_mutex);
    for (unsigned i = 0; i < record_count; i++) if (!memcmp(records[i].address, address, 6)) {
        memcpy(key, records[i].key, 16); *type = (link_key_type_t)records[i].type; found = 1; break;
    }
    pthread_mutex_unlock(&database_mutex); return found;
}
static void db_save_locked(void) {
    if (!database_path[0]) return;
    char temporary[sizeof(database_path) + 8]; int n = snprintf(temporary, sizeof(temporary), "%s.tmp", database_path);
    if (n < 0 || (size_t)n >= sizeof(temporary)) return;
    FILE *file = fopen(temporary, "wb"); if (!file) return;
    size_t written = fwrite(records, sizeof(records[0]), record_count, file);
    fflush(file); fsync(fileno(file)); fclose(file);
    if (written == record_count) { if (rename(temporary, database_path) != 0) unlink(temporary); } else unlink(temporary);
}
static void db_put(bd_addr_t address, link_key_t key, link_key_type_t type) {
    pthread_mutex_lock(&database_mutex); unsigned index = record_count;
    for (unsigned i = 0; i < record_count; i++) if (!memcmp(records[i].address, address, 6)) { index = i; break; }
    if (index == NSSC_LINK_KEY_SLOTS) index = NSSC_LINK_KEY_SLOTS - 1;
    if (index == record_count && record_count < NSSC_LINK_KEY_SLOTS) record_count++;
    memcpy(records[index].address, address, 6); memcpy(records[index].key, key, 16);
    records[index].type = (uint8_t)type; db_save_locked(); pthread_mutex_unlock(&database_mutex);
}
static void db_delete(bd_addr_t address) {
    pthread_mutex_lock(&database_mutex);
    for (unsigned i = 0; i < record_count; i++) if (!memcmp(records[i].address, address, 6)) {
        if (i + 1 < record_count) memmove(&records[i], &records[i + 1], (record_count - i - 1) * sizeof(records[0]));
        record_count--; memset(&records[record_count], 0, sizeof(records[0])); db_save_locked(); break;
    }
    pthread_mutex_unlock(&database_mutex);
}
static int db_iterator_init(btstack_link_key_iterator_t *it) { it->context = (void *)(uintptr_t)0; return 1; }
static int db_iterator_next(btstack_link_key_iterator_t *it, bd_addr_t address, link_key_t key, link_key_type_t *type) {
    uintptr_t index = (uintptr_t)it->context; int found = 0; pthread_mutex_lock(&database_mutex);
    if (index < record_count) { memcpy(address, records[index].address, 6); memcpy(key, records[index].key, 16); *type = (link_key_type_t)records[index].type; it->context = (void *)(index + 1); found = 1; }
    pthread_mutex_unlock(&database_mutex); return found;
}
static void db_iterator_done(btstack_link_key_iterator_t *it) { (void)it; }
static const btstack_link_key_db_t nssc_link_key_db = { db_open, db_set_local_bd_addr, db_close, db_get, db_put, db_delete, db_iterator_init, db_iterator_next, db_iterator_done };
const btstack_link_key_db_t *nssc_link_key_db_instance(void) { return &nssc_link_key_db; }
