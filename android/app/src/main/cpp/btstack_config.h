#ifndef NSSC_BTSTACK_CONFIG_H
#define NSSC_BTSTACK_CONFIG_H
/*
 * Use BTstack's malloc-backed memory allocator on Android.
 *
 * Do not define MAX_NR_AVDTP_STREAM_ENDPOINTS or MAX_NR_AVDTP_CONNECTIONS
 * alongside HAVE_MALLOC: btstack_memory.c prioritises those fixed-pool
 * definitions, but this host does not call btstack_memory_init() to create
 * those pools. The resulting endpoint allocation returns NULL.
 */
#define HAVE_MALLOC
#define HAVE_POSIX_TIME
#define HAVE_POSIX_FILE_IO
#define ENABLE_CLASSIC
#define ENABLE_BLE
#define ENABLE_LE_CENTRAL
#define ENABLE_LE_PERIPHERAL
#define ENABLE_LE_SECURE_CONNECTIONS
#define ENABLE_MICRO_ECC_P256
#define ENABLE_SOFTWARE_AES128
#define ENABLE_LOG_ERROR
#define ENABLE_LOG_INFO
#define ENABLE_A2DP_EXPLICIT_CONFIG
#define ENABLE_L2CAP_ENHANCED_RETRANSMISSION_MODE
#define HCI_ACL_PAYLOAD_SIZE (1691 + 4)
#define HCI_INCOMING_PRE_BUFFER_SIZE 14
#define NVM_NUM_LINK_KEYS 16
#define MAX_NR_LE_DEVICE_DB_ENTRIES 16
#define MAX_NR_A2DP_SOURCE_CONNECTIONS 1
#endif
