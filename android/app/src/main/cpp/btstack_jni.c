#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include "btstack_config.h"
#include "btstack_run_loop.h"
#include "btstack_run_loop_posix.h"
#include "btstack_event.h"
#include "hci.h"
#include "hci_transport.h"
#include "hci_cmd.h"
#include "gap.h"
#include "btstack_defines.h"
#include "classic/btstack_link_key_db.h"
void nssc_link_key_db_set_path(const char *directory);
const btstack_link_key_db_t * nssc_link_key_db_instance(void);
#include "classic/a2dp_source.h"
#include "classic/avrcp.h"
#include "classic/avrcp_target.h"
#include "classic/avdtp.h"
#include "classic/avdtp_source.h"
#include "classic/sdp_server.h"
#include "l2cap.h"

typedef struct packet_node {
    struct packet_node *next;
    uint8_t type;
    uint16_t size;
    uint8_t bytes[];
} packet_node_t;

static JavaVM *g_vm;
static jobject g_backend;
static jmethodID g_send_method, g_log_method;
static pthread_t g_thread;
static pthread_mutex_t g_queue_mutex = PTHREAD_MUTEX_INITIALIZER;
static packet_node_t *g_queue_head, *g_queue_tail;
static atomic_int g_started, g_running, g_loop_ready;
static void (*g_packet_handler)(uint8_t, uint8_t *, uint16_t);
static btstack_data_source_t g_rx_data_source;
static btstack_packet_callback_registration_t g_hci_event_registration;
static btstack_context_callback_registration_t g_api_callback;
static jmethodID g_device_method, g_state_method, g_stream_method;
static jmethodID g_remote_command_method;
static atomic_int g_api_command;
static uint8_t g_inquiry_duration = 12;
static bd_addr_t g_connect_addr;
static hci_con_handle_t g_connection_handle = HCI_CON_HANDLE_INVALID;
static atomic_int g_profile_ready;
static uint16_t g_a2dp_cid;
static uint8_t g_local_seid, g_remote_seid, g_remote_ssc_caps;
static atomic_int g_requested_mode = 0x02;
static atomic_int g_streaming;
static uint8_t g_can_send_requested;
static atomic_int g_connection_busy;
static char g_local_name[] = "NSSC Android";
static atomic_int g_media_mtu;
static uint32_t g_media_sent_packets, g_media_send_failures;
static uint8_t g_sdp_record[256];
static uint8_t g_avrcp_target_sdp_record[256];
static uint8_t g_ssc_caps[7] = {0x75, 0x00, 0x00, 0x00, 0x03, 0x01, 0x3E};
static uint8_t g_ssc_default_config[7] = {0x75, 0x00, 0x00, 0x00, 0x03, 0x01, 0x02};
static uint8_t g_ssc_set_config[7];
static uint8_t g_ssc_config_started;

#define INQUIRY_NAME_QUEUE_CAPACITY 64
typedef struct {
    bd_addr_t addr;
    uint8_t page_scan_repetition_mode;
    uint16_t clock_offset;
    int8_t rssi;
} inquiry_name_entry_t;
static inquiry_name_entry_t g_inquiry_names[INQUIRY_NAME_QUEUE_CAPACITY];
static unsigned g_inquiry_name_count, g_inquiry_name_next;
static uint8_t g_inquiry_complete;
static uint8_t g_remote_name_active;

static void nssc_log(const char *message);
static void java_state(const char *state);

static void start_next_remote_name_request(void) {
    if (!g_inquiry_complete || g_remote_name_active) return;
    while (g_inquiry_name_next < g_inquiry_name_count) {
        inquiry_name_entry_t *entry = &g_inquiry_names[g_inquiry_name_next++];
        int status = gap_remote_name_request(entry->addr,
            entry->page_scan_repetition_mode, entry->clock_offset);
        char address[18], line[112];
        snprintf(address, sizeof(address), "%02X:%02X:%02X:%02X:%02X:%02X",
            entry->addr[5], entry->addr[4], entry->addr[3],
            entry->addr[2], entry->addr[1], entry->addr[0]);
        snprintf(line, sizeof(line), "Remote name request %s status=0x%02X", address, status);
        nssc_log(line);
        if (status == ERROR_CODE_SUCCESS) {
            g_remote_name_active = 1;
            return;
        }
    }
    java_state("scan complete; device names resolved");
}
#define MEDIA_QUEUE_SLOTS 16
#define MEDIA_PACKET_MAX 1600
typedef struct { uint16_t len; uint32_t timestamp; uint8_t marker; uint8_t data[MEDIA_PACKET_MAX]; } media_slot_t;
static media_slot_t g_media_queue[MEDIA_QUEUE_SLOTS];
static unsigned g_media_head, g_media_tail, g_media_count;
static pthread_mutex_t g_media_mutex = PTHREAD_MUTEX_INITIALIZER;

static void nssc_log(const char *message) {
    if (!g_vm || !g_backend || !g_log_method) return;
    JNIEnv *env = NULL; int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
        attached = 1;
    }
    jstring text = (*env)->NewStringUTF(env, message ? message : "");
    if (text) {
        (*env)->CallVoidMethod(env, g_backend, g_log_method, text);
        (*env)->DeleteLocalRef(env, text);
    }
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static int nssc_send_to_java(uint8_t type, uint8_t *packet, int size) {
    if (!g_vm || !g_backend || !g_send_method || size <= 0) return -1;
    JNIEnv *env = NULL; int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return -1;
        attached = 1;
    }
    jbyteArray bytes = (*env)->NewByteArray(env, size);
    jboolean accepted = JNI_FALSE;
    if (bytes) {
        (*env)->SetByteArrayRegion(env, bytes, 0, size, (const jbyte *)packet);
        accepted = (*env)->CallBooleanMethod(env, g_backend, g_send_method, (jint)type, bytes);
        (*env)->DeleteLocalRef(env, bytes);
    }
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); (*env)->ExceptionClear(env); accepted = JNI_FALSE; }
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
    return accepted == JNI_TRUE ? 0 : -1;
}

static void transport_init(const void *config) { (void)config; }
static int transport_open(void) { nssc_log("BTstack USB bridge opened"); return 0; }
static int transport_close(void) { return 0; }
static void transport_register(void (*handler)(uint8_t, uint8_t *, uint16_t)) { g_packet_handler = handler; }
static int transport_can_send(uint8_t type) { (void)type; return 1; }
static int transport_send(uint8_t type, uint8_t *packet, int size) {
    return nssc_send_to_java(type, packet, size);
}
static const hci_transport_t nssc_transport = {
    "NSSC Android USB bridge", transport_init, transport_open, transport_close,
    transport_register, transport_can_send, transport_send, NULL, NULL, NULL
};

static void dispatch_rx_packets(btstack_data_source_t *ds, btstack_data_source_callback_type_t type) {
    (void)ds;
    if (type != DATA_SOURCE_CALLBACK_POLL) return;
    for (;;) {
        pthread_mutex_lock(&g_queue_mutex);
        packet_node_t *node = g_queue_head;
        if (node) { g_queue_head = node->next; if (!g_queue_head) g_queue_tail = NULL; }
        pthread_mutex_unlock(&g_queue_mutex);
        if (!node) break;
        if (g_packet_handler) g_packet_handler(node->type, node->bytes, node->size);
        free(node);
    }
}

static void java_state(const char *state) {
    if (!g_vm || !g_backend || !g_state_method) return;
    JNIEnv *env = NULL; int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
        attached = 1;
    }
    jstring value = (*env)->NewStringUTF(env, state);
    if (value) { (*env)->CallVoidMethod(env, g_backend, g_state_method, value); (*env)->DeleteLocalRef(env, value); }
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void java_remote_command(uint8_t operation_id, uint8_t pressed) {
    if (!g_vm || !g_backend || !g_remote_command_method) return;
    JNIEnv *env = NULL; int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
        attached = 1;
    }
    (*env)->CallVoidMethod(env, g_backend, g_remote_command_method, (jint)operation_id, (jboolean)(pressed != 0));
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void avrcp_target_event_handler(uint8_t packet_type, uint16_t channel, uint8_t *packet, uint16_t size) {
    (void)channel;
    if (packet_type != HCI_EVENT_PACKET || size < 3 || packet[0] != HCI_EVENT_AVRCP_META) return;
    const uint8_t subevent = hci_event_avrcp_meta_get_subevent_code(packet);
    if (subevent == AVRCP_SUBEVENT_CONNECTION_ESTABLISHED) {
        char line[112];
        snprintf(line, sizeof(line), "AVRCP target connection established event (packet size=%u)", size);
        nssc_log(line);
    } else if (subevent == AVRCP_SUBEVENT_OPERATION && size >= 7) {
        const uint8_t operation = avrcp_subevent_operation_get_operation_id(packet);
        const uint8_t pressed = avrcp_subevent_operation_get_button_pressed(packet);
        char line[96];
        snprintf(line, sizeof(line), "AVRCP target operation 0x%02X %s",
                 operation, pressed ? "pressed" : "released");
        nssc_log(line);
        java_remote_command(operation, pressed);
    }
}

static void java_device(const bd_addr_t addr, const char *name, int rssi) {
    if (!g_vm || !g_backend || !g_device_method) return;
    char address[18];
    snprintf(address, sizeof(address), "%02X:%02X:%02X:%02X:%02X:%02X",
        addr[5], addr[4], addr[3], addr[2], addr[1], addr[0]);
    JNIEnv *env = NULL; int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
        attached = 1;
    }
    jstring a = (*env)->NewStringUTF(env, address);
    jstring n = (*env)->NewStringUTF(env, name ? name : "");
    if (a && n) (*env)->CallVoidMethod(env, g_backend, g_device_method, a, n, (jint)rssi);
    if (a) (*env)->DeleteLocalRef(env, a);
    if (n) (*env)->DeleteLocalRef(env, n);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void api_callback(void *context) {
    (void)context;
    int command = atomic_exchange(&g_api_command, 0);
    if (command == 1) {
        g_inquiry_name_count = 0;
        g_inquiry_name_next = 0;
        g_inquiry_complete = 0;
        g_remote_name_active = 0;
        int status = gap_inquiry_start(g_inquiry_duration);
        char line[96];
        snprintf(line, sizeof(line), "BTstack inquiry started duration=%u units (~%u seconds)",
            g_inquiry_duration, (unsigned)g_inquiry_duration * 128 / 100);
        nssc_log(status == ERROR_CODE_SUCCESS ? line : "BTstack inquiry start failed");
        java_state(status == ERROR_CODE_SUCCESS ? "scanning" : "scan failed");
    } else if (command == 2) {
        gap_inquiry_stop();
        java_state("scan stopped");
    } else if (command == 3) {
        if (!atomic_load(&g_profile_ready)) { atomic_store(&g_connection_busy, 0); java_state("BTstack profiles not ready"); return; }
        gap_ssp_set_enable(1);
        g_ssc_config_started = 0;
        g_remote_seid = 0;
        g_remote_ssc_caps = 0;
        g_streaming = 0;
        pthread_mutex_lock(&g_media_mutex);
        g_media_head = g_media_tail = g_media_count = 0;
        pthread_mutex_unlock(&g_media_mutex);
        g_connection_handle = HCI_CON_HANDLE_INVALID;
        g_a2dp_cid = 0;
        atomic_store(&g_connection_busy, 1);
        uint8_t establish_status = a2dp_source_establish_stream(g_connect_addr, &g_a2dp_cid);
        char establish_line[128];
        snprintf(establish_line, sizeof(establish_line),
                 "BTstack A2DP establish requested: status=0x%02X cid=0x%04X",
                 establish_status, g_a2dp_cid);
        nssc_log(establish_line);
        if (establish_status != ERROR_CODE_SUCCESS) {
            atomic_store(&g_connection_busy, 0);
            g_a2dp_cid = 0;
            java_state("BTstack A2DP connection request rejected");
        } else {
            java_state("BTstack A2DP connection started; SDP and security handled by BTstack");
        }
    } else if (command == 4) {
        if (g_a2dp_cid) a2dp_source_disconnect(g_a2dp_cid);
        if (g_connection_handle != HCI_CON_HANDLE_INVALID)
            hci_send_cmd(&hci_disconnect, g_connection_handle, 0x13);
        java_state("disconnecting");
    } else if (command == 5) {
        if (g_streaming && g_a2dp_cid && g_local_seid && !g_can_send_requested) {
            g_can_send_requested = 1;
            a2dp_source_stream_endpoint_request_can_send_now(g_a2dp_cid, g_local_seid);
        }
    }
}

static void schedule_api(int command) {
    atomic_store(&g_api_command, command);
    g_api_callback.callback = &api_callback;
    g_api_callback.context = NULL;
    btstack_run_loop_execute_on_main_thread(&g_api_callback);
}

static void configure_remote_ssc(uint16_t cid) {
    char line[160];
    if (g_ssc_config_started) {
        nssc_log("SSC configuration already submitted; ignoring duplicate capabilities-complete event");
        return;
    }
    if (!g_remote_seid) {
        snprintf(line, sizeof(line), "SSC capabilities complete but no matching remote SEP was parsed (cid=0x%04X, local_seid=%u)", cid, g_local_seid);
        nssc_log(line);
        java_state("SSC endpoint match missing after capabilities discovery");
        return;
    }
    if (!g_local_seid) {
        nssc_log("SSC capabilities complete but local SSC endpoint is not registered");
        java_state("local SSC endpoint unavailable");
        return;
    }
    if ((g_remote_ssc_caps & g_requested_mode) != g_requested_mode ||
        (g_requested_mode == 0x02 && (g_remote_ssc_caps & 0x01))) {
        snprintf(line, sizeof(line), "Remote SSC caps 0x%02X do not support requested mode 0x%02X",
                 g_remote_ssc_caps, g_requested_mode);
        nssc_log(line);
        java_state("requested SSC mode unsupported");
        return;
    }
    memcpy(g_ssc_set_config, g_ssc_caps, sizeof(g_ssc_set_config));
    g_ssc_set_config[6] = g_requested_mode | (g_remote_ssc_caps & 0x08);
    snprintf(line, sizeof(line), "Submitting SSC SetConfiguration cid=0x%04X local=%u remote=%u codec=75:0103 info=%02X %02X %02X %02X %02X %02X %02X",
             cid, g_local_seid, g_remote_seid, g_ssc_set_config[0], g_ssc_set_config[1],
             g_ssc_set_config[2], g_ssc_set_config[3], g_ssc_set_config[4],
             g_ssc_set_config[5], g_ssc_set_config[6]);
    nssc_log(line);
    uint8_t status = a2dp_source_set_config_other(cid, g_local_seid, g_remote_seid,
                                                   g_ssc_set_config, sizeof(g_ssc_set_config));
    snprintf(line, sizeof(line), "SSC SetConfiguration API result=0x%02X", status);
    nssc_log(line);
    if (status == ERROR_CODE_SUCCESS) g_ssc_config_started = 1;
    java_state(status == ERROR_CODE_SUCCESS ? "SSC SetConfiguration submitted" : "SSC SetConfiguration API rejected");
}

static void a2dp_event_handler(uint8_t packet_type, uint16_t channel, uint8_t *packet, uint16_t size);

static void a2dp_source_init_nssc(void) {
    /* Match BlueCaster's Classic GAP setup before any profiles or links exist. */
    gap_ssp_set_enable(1);
    gap_ssp_set_io_capability(SSP_IO_CAPABILITY_NO_INPUT_NO_OUTPUT);
    gap_ssp_set_authentication_requirement(SSP_IO_AUTHREQ_MITM_PROTECTION_NOT_REQUIRED_GENERAL_BONDING);
    /* SSP confirmation is handled explicitly in hci_event_handler below. */
    gap_set_required_encryption_key_size(7);
    gap_set_local_name(g_local_name);
    gap_set_class_of_device(0x200428); /* Audio / Hi-Fi audio device / A2DP source */
    hci_set_master_slave_policy(0); /* Match official BTstack A2DP Source example. */
    gap_set_page_timeout(0x8000); /* 20 seconds */
    hci_set_inquiry_mode(INQUIRY_MODE_RSSI_AND_EIR);
    l2cap_init();
    sdp_init();
    a2dp_source_init();
    a2dp_source_register_packet_handler(&a2dp_event_handler);

    // Keep only the AVRCP Target role for incoming earbud media-button commands.
    // Do not initiate an AVRCP Controller connection or negotiate absolute volume.
    avrcp_target_init();
    avrcp_target_register_packet_handler(&avrcp_target_event_handler);
    avrcp_target_create_sdp_record(g_avrcp_target_sdp_record,
        sdp_create_service_record_handle(), AVRCP_FEATURE_MASK_CATEGORY_PLAYER_OR_RECORDER, "NSSC", "NSSC");
    uint8_t avrcp_target_sdp_status = sdp_register_service(g_avrcp_target_sdp_record);
    char avrcp_sdp_line[96];
    snprintf(avrcp_sdp_line, sizeof(avrcp_sdp_line),
        "AVRCP Target SDP registration status=0x%02X", avrcp_target_sdp_status);
    nssc_log(avrcp_sdp_line);

    avdtp_stream_endpoint_t *endpoint = a2dp_source_create_stream_endpoint(
        AVDTP_AUDIO, AVDTP_CODEC_NON_A2DP, g_ssc_caps, sizeof(g_ssc_caps),
        g_ssc_default_config, sizeof(g_ssc_default_config));
    if (!endpoint) { nssc_log("BTstack SSC endpoint registration failed"); return; }
    g_local_seid = avdtp_stream_endpoint_seid(endpoint);
    // a2dp_source_create_stream_endpoint() already registers media transport,
    // codec and delay-reporting categories. Do not register delay reporting twice.
    memset(g_sdp_record, 0, sizeof(g_sdp_record));
    a2dp_source_create_sdp_record(g_sdp_record, sdp_create_service_record_handle(),
                                  AVDTP_SOURCE_FEATURE_MASK_PLAYER, "NSSC", "NSSC");
    uint8_t sdp_status = sdp_register_service(g_sdp_record);
    if (sdp_status != ERROR_CODE_SUCCESS) {
        char line[128];
        snprintf(line, sizeof(line), "A2DP SDP registration failed: status=0x%02X", sdp_status);
        nssc_log(line);
        avdtp_source_finalize_stream_endpoint(endpoint);
        g_local_seid = 0;
        java_state("BTstack profile initialisation failed: SDP registration");
        return;
    }
    char line[160];
    snprintf(line, sizeof(line), "SSC endpoint SEID=%u caps=75 00 00 00 03 01 3E; SDP registration successful",
             g_local_seid);
    nssc_log(line);
    atomic_store(&g_profile_ready, 1);
    java_state("BTstack ready: SSC endpoint and SDP registered");
}

static void a2dp_event_handler(uint8_t packet_type, uint16_t channel, uint8_t *packet, uint16_t size) {
    (void)channel;
    if (packet_type != HCI_EVENT_PACKET || size < 3 || packet[0] != HCI_EVENT_A2DP_META) return;
    uint8_t subevent = hci_event_a2dp_meta_get_subevent_code(packet);
    if (subevent == A2DP_SUBEVENT_SIGNALING_CONNECTION_ESTABLISHED) {
        if (size < 14) {
            char line[96];
            snprintf(line, sizeof(line), "A2DP signalling event truncated: size=%u", size);
            nssc_log(line);
            return;
        }
        g_a2dp_cid = little_endian_read_16(packet, 3);
        uint8_t status = packet[13];
        char line[192];
        size_t used = (size_t)snprintf(line, sizeof(line),
            "A2DP signalling %s: status=0x%02X cid=0x%04X event_size=%u raw=",
            status == ERROR_CODE_SUCCESS ? "connected" : "FAILED", status, g_a2dp_cid, size);
        for (uint16_t i = 0; i < size && i < 20 && used + 4 < sizeof(line); i++)
            used += (size_t)snprintf(line + used, sizeof(line) - used, "%02X%s", packet[i], i + 1 < size && i < 19 ? " " : "");
        nssc_log(line);
        if (status == ERROR_CODE_SUCCESS) {
            java_state("A2DP signalling connected; discovering SSC");
        } else {
            // Keep the CID until BTstack confirms that the signalling channel has
            // actually been released. Clearing it here loses the only identifier
            // needed to finish teardown and can leave g_connection_busy latched.
            java_state("A2DP signalling failed; releasing failed channel");
            g_ssc_config_started = 0;
            g_remote_seid = 0;
            g_remote_ssc_caps = 0;
            g_streaming = 0;
            g_can_send_requested = 0;
            atomic_store(&g_media_mtu, 0);
            pthread_mutex_lock(&g_media_mutex);
            g_media_head = g_media_tail = g_media_count = 0;
            pthread_mutex_unlock(&g_media_mutex);
            if (g_a2dp_cid != 0) {
                uint8_t disconnect_status = a2dp_source_disconnect(g_a2dp_cid);
                char disconnect_line[112];
                snprintf(disconnect_line, sizeof(disconnect_line),
                         "A2DP failed-channel teardown requested cid=0x%04X status=0x%02X",
                         g_a2dp_cid, disconnect_status);
                nssc_log(disconnect_line);
            } else {
                // No signalling CID was allocated; there will be no A2DP release
                // event to unlock the connection attempt.
                atomic_store(&g_connection_busy, 0);
                java_state("A2DP setup failed; ready to retry");
            }
        }
    } else if (subevent == A2DP_SUBEVENT_SIGNALING_CONNECTION_RELEASED) {
        if (size < 5) {
            nssc_log("A2DP signalling-release event truncated");
            return;
        }
        uint16_t released_cid =
            a2dp_subevent_signaling_connection_released_get_a2dp_cid(packet);
        char line[112];
        snprintf(line, sizeof(line),
                 "A2DP signalling channel released cid=0x%04X active_cid=0x%04X",
                 released_cid, g_a2dp_cid);
        nssc_log(line);
        if (released_cid == g_a2dp_cid) {
            g_a2dp_cid = 0;
            g_ssc_config_started = 0;
            g_remote_seid = 0;
            g_remote_ssc_caps = 0;
            g_streaming = 0;
            g_can_send_requested = 0;
            atomic_store(&g_media_mtu, 0);
            pthread_mutex_lock(&g_media_mutex);
            g_media_head = g_media_tail = g_media_count = 0;
            pthread_mutex_unlock(&g_media_mutex);
            atomic_store(&g_connection_busy, 0);
            java_state("A2DP signalling released; ready to retry");
        }
    } else if (subevent == A2DP_SUBEVENT_SIGNALING_MEDIA_CODEC_OTHER_CAPABILITY) {
        // BTstack event format is: subevent(1), cid(2), remote_seid(1),
        // media_type(1), codec_type(1), info_len(2), info(info_len).
        // Including the 2-byte HCI event header, codec information starts at
        // byte 10. The old 13+info_len guard discarded valid 7-byte SSC events
        // (17 bytes total), so the remote SEP was never recorded.
        if (size < 12) {
            nssc_log("Ignoring truncated A2DP vendor-codec capability event header");
            return;
        }
        uint8_t remote_seid = a2dp_subevent_signaling_media_codec_other_capability_get_remote_seid(packet);
        uint8_t media_type = a2dp_subevent_signaling_media_codec_other_capability_get_media_type(packet);
        uint8_t codec_type = a2dp_subevent_signaling_media_codec_other_capability_get_media_codec_type(packet);
        uint16_t info_len = a2dp_subevent_signaling_media_codec_other_capability_get_media_codec_information_len(packet);
        const uint8_t *info = a2dp_subevent_signaling_media_codec_other_capability_get_media_codec_information(packet);
        const uint8_t *event_end = packet + size;
        if (info < packet || info > event_end || (size_t)(event_end - info) < info_len) {
            nssc_log("Ignoring truncated A2DP vendor-codec information payload");
            return;
        }
        char line[160];
        snprintf(line, sizeof(line), "A2DP vendor codec capability: SEP=%u media=%u codec_type=0x%02X info_len=%u",
                 remote_seid, media_type, codec_type, info_len);
        nssc_log(line);
        if (media_type == AVDTP_AUDIO && codec_type == AVDTP_CODEC_NON_A2DP &&
            info_len >= 7 && info[0] == 0x75 && info[1] == 0 && info[2] == 0 && info[3] == 0 &&
            info[4] == 0x03 && info[5] == 0x01) {
            g_remote_seid = remote_seid;
            g_remote_ssc_caps = info[6];
            snprintf(line, sizeof(line), "Matched Samsung SSC endpoint: SEP=%u vendor=0x00000075 codec=0x0103 caps=0x%02X",
                     remote_seid, g_remote_ssc_caps);
            nssc_log(line);
        }
    } else if (subevent == A2DP_SUBEVENT_SIGNALING_CAPABILITIES_COMPLETE) {
        char line[96];
        snprintf(line, sizeof(line), "A2DP capabilities discovery complete cid=0x%04X remote_ssc_seid=%u caps=0x%02X",
                 g_a2dp_cid, g_remote_seid, g_remote_ssc_caps);
        nssc_log(line);
        configure_remote_ssc(g_a2dp_cid);
    } else if (subevent == A2DP_SUBEVENT_STREAM_ESTABLISHED && size >= 14) {
        uint8_t status = a2dp_subevent_stream_established_get_status(packet);
        uint16_t event_cid = a2dp_subevent_stream_established_get_a2dp_cid(packet);
        uint8_t event_local_seid = a2dp_subevent_stream_established_get_local_seid(packet);
        uint8_t event_remote_seid = a2dp_subevent_stream_established_get_remote_seid(packet);
        g_a2dp_cid = event_cid;
        g_remote_seid = event_remote_seid;
        // The registered local SEP is process-wide BTstack state. A failed
        // stream-establishment event may carry local_seid=0; never let that
        // transient event value erase the endpoint needed by later retries.
        if (status == ERROR_CODE_SUCCESS) {
            if (event_local_seid != 0 && event_local_seid != g_local_seid) {
                char mismatch[128];
                snprintf(mismatch, sizeof(mismatch),
                    "A2DP stream event local SEID=%u differs from registered SSC SEID=%u; retaining registered SEID",
                    event_local_seid, g_local_seid);
                nssc_log(mismatch);
            }
            if (!g_local_seid) {
                nssc_log("A2DP stream reported success but registered local SSC SEID is zero");
                java_state("A2DP stream rejected: local SSC endpoint lost");
                return;
            }
            int mtu = a2dp_max_media_payload_size(g_a2dp_cid, g_local_seid);
            g_media_mtu = mtu > 0 ? (uint16_t)mtu : 0;
            char line[100];
            snprintf(line, sizeof(line), "A2DP stream open: local=%u remote=%u media_mtu=%u SSC_mode=0x%02X caps=0x%02X", g_local_seid, g_remote_seid, g_media_mtu, g_ssc_set_config[6], g_remote_ssc_caps);
            nssc_log(line);
            uint8_t start_status = a2dp_source_start_stream(g_a2dp_cid, g_local_seid);
            snprintf(line, sizeof(line), "A2DP Start requested status=0x%02X", start_status);
            nssc_log(line);
        } else {
            nssc_log("A2DP stream establishment failed");
            java_state("A2DP stream open failed");
        }
    } else if (subevent == A2DP_SUBEVENT_STREAM_STARTED) {
        g_streaming = 1;
        g_can_send_requested = 0;
        g_media_sent_packets = 0;
        g_media_send_failures = 0;
        java_state("SSC stream started");
        if (g_vm && g_backend && g_stream_method) {
            JNIEnv *env = NULL; int attached = 0;
            if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
                if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) == JNI_OK) attached = 1;
            }
            if (env) (*env)->CallVoidMethod(env, g_backend, g_stream_method, (jint)g_media_mtu);
            if (env && (*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            if (attached) (*g_vm)->DetachCurrentThread(g_vm);
        }
        schedule_api(5);
    } else if (subevent == A2DP_SUBEVENT_STREAMING_CAN_SEND_MEDIA_PACKET_NOW) {
        g_can_send_requested = 0;
        uint16_t cid = a2dp_subevent_streaming_can_send_media_packet_now_get_a2dp_cid(packet);
        uint8_t seid = a2dp_subevent_streaming_can_send_media_packet_now_get_local_seid(packet);
        media_slot_t slot;
        int have_packet = 0;
        pthread_mutex_lock(&g_media_mutex);
        if (g_media_count) {
            slot = g_media_queue[g_media_head];
            g_media_head = (g_media_head + 1) % MEDIA_QUEUE_SLOTS;
            g_media_count--;
            have_packet = 1;
        }
        pthread_mutex_unlock(&g_media_mutex);
        if (have_packet && slot.len <= g_media_mtu) {
            uint8_t status = a2dp_source_stream_send_media_payload_rtp(
                cid, seid, slot.marker, slot.timestamp, slot.data, slot.len);
            if (status == ERROR_CODE_SUCCESS) {
                g_media_sent_packets++;
                if (g_media_sent_packets <= 5 || (g_media_sent_packets % 100) == 0) {
                    char line[192];
                    snprintf(line, sizeof(line),
                        "SSC media TX accepted packets=%u bytes=%u timestamp=%u mtu=%d frame_header=%02X %02X %02X %02X",
                        g_media_sent_packets, slot.len, slot.timestamp, atomic_load(&g_media_mtu),
                        slot.len > 0 ? slot.data[0] : 0, slot.len > 1 ? slot.data[1] : 0,
                        slot.len > 2 ? slot.data[2] : 0, slot.len > 3 ? slot.data[3] : 0);
                    nssc_log(line);
                }
            } else {
                g_media_send_failures++;
                char line[112];
                snprintf(line, sizeof(line), "SSC media TX failed status=0x%02X failures=%u",
                         status, g_media_send_failures);
                nssc_log(line);
            }
        } else if (have_packet) {
            nssc_log("SSC media packet dropped: exceeds negotiated media MTU");
        }
        pthread_mutex_lock(&g_media_mutex);
        int pending = g_media_count != 0;
        pthread_mutex_unlock(&g_media_mutex);
        if (pending) schedule_api(5);
    } else if (subevent == A2DP_SUBEVENT_STREAM_SUSPENDED ||
               subevent == A2DP_SUBEVENT_STREAM_STOPPED ||
               subevent == A2DP_SUBEVENT_STREAM_RELEASED) {
        g_streaming = 0;
        g_can_send_requested = 0;
        pthread_mutex_lock(&g_media_mutex);
        g_media_head = g_media_tail = g_media_count = 0;
        pthread_mutex_unlock(&g_media_mutex);
        java_state("A2DP stream stopped");
    }
}

static void hci_event_handler(uint8_t packet_type, uint16_t channel, uint8_t *packet, uint16_t size) {
    (void)packet_type;
    (void)channel;
    if (size < 2) return;
    uint8_t event = packet[0];
    if (event == BTSTACK_EVENT_STATE && size >= 3 && packet[2] == HCI_STATE_WORKING &&
        !atomic_load(&g_profile_ready)) a2dp_source_init_nssc();
    if (event == GAP_EVENT_INQUIRY_RESULT && size >= 27) {
        bd_addr_t addr;
        gap_event_inquiry_result_get_bd_addr(packet, addr);
        int rssi = gap_event_inquiry_result_get_rssi_available(packet) ?
            gap_event_inquiry_result_get_rssi(packet) : 0;
        uint8_t page_scan = gap_event_inquiry_result_get_page_scan_repetition_mode(packet);
        uint16_t clock_offset = gap_event_inquiry_result_get_clock_offset(packet);
        uint32_t cod = gap_event_inquiry_result_get_class_of_device(packet);
        char name[249] = {0};
        uint8_t name_available = gap_event_inquiry_result_get_name_available(packet);
        uint8_t name_len = gap_event_inquiry_result_get_name_len(packet);
        if (name_available && name_len > 0) {
            uint8_t n = name_len > 248 ? 248 : name_len;
            if (n > size - 27) n = (uint8_t)(size - 27);
            memcpy(name, gap_event_inquiry_result_get_name(packet), n);
        }
        char address[18], line[160];
        snprintf(address, sizeof(address), "%02X:%02X:%02X:%02X:%02X:%02X",
            addr[5], addr[4], addr[3], addr[2], addr[1], addr[0]);
        snprintf(line, sizeof(line),
            "Inquiry result %s RSSI=%d CoD=0x%06lX pageScan=%u nameAvailable=%u nameLen=%u",
            address, rssi, (unsigned long)cod, page_scan, name_available, name_len);
        nssc_log(line);
        java_device(addr, name, rssi);
        if (!name_available && !g_inquiry_complete &&
            g_inquiry_name_count < INQUIRY_NAME_QUEUE_CAPACITY) {
            inquiry_name_entry_t *entry = &g_inquiry_names[g_inquiry_name_count++];
            memcpy(entry->addr, addr, sizeof(bd_addr_t));
            entry->page_scan_repetition_mode = page_scan;
            entry->clock_offset = clock_offset;
            entry->rssi = (int8_t)rssi;
        }
    } else if (event == GAP_EVENT_INQUIRY_COMPLETE) {
        g_inquiry_complete = 1;
        g_remote_name_active = 0;
        nssc_log("BTstack inquiry complete; device list is ready, resolving missing names in background");
        // Discovery is complete. Publish this immediately so the UI can stop
        // its scan indicator; remote-name requests continue asynchronously and
        // update the existing device rows as each name arrives.
        java_state("scan complete; resolving device names in background");
        start_next_remote_name_request();
    } else if (event == HCI_EVENT_REMOTE_NAME_REQUEST_COMPLETE && size >= 257) {
        uint8_t status = hci_event_remote_name_request_complete_get_status(packet);
        bd_addr_t addr;
        hci_event_remote_name_request_complete_get_bd_addr(packet, addr);
        char name[249] = {0};
        if (status == ERROR_CODE_SUCCESS) {
            memcpy(name, hci_event_remote_name_request_complete_get_remote_name(packet), 248);
            name[248] = 0;
            size_t n = strnlen(name, 248);
            while (n > 0 && (name[n - 1] == ' ' || name[n - 1] == '\t')) name[--n] = 0;
        }
        int rssi = 0;
        for (unsigned i = 0; i < g_inquiry_name_count; i++) {
            if (memcmp(g_inquiry_names[i].addr, addr, sizeof(bd_addr_t)) == 0) {
                rssi = g_inquiry_names[i].rssi;
                break;
            }
        }
        java_device(addr, name, rssi);
        char address[18], line[112];
        snprintf(address, sizeof(address), "%02X:%02X:%02X:%02X:%02X:%02X",
            addr[5], addr[4], addr[3], addr[2], addr[1], addr[0]);
        snprintf(line, sizeof(line), "Remote name complete %s status=0x%02X name=%s",
            address, status, name[0] ? name : "(unavailable)");
        nssc_log(line);
        g_remote_name_active = 0;
        start_next_remote_name_request();
    } else if (event == HCI_EVENT_CONNECTION_COMPLETE && size >= 13) {
        uint8_t status = hci_event_connection_complete_get_status(packet);
        bd_addr_t peer;
        hci_event_connection_complete_get_bd_addr(packet, peer);
        if (memcmp(peer, g_connect_addr, sizeof(bd_addr_t)) == 0) {
            if (status == ERROR_CODE_SUCCESS) {
                g_connection_handle = little_endian_read_16(packet, 3);
                nssc_log("BTstack ACL link connected; profile state machine owns connection setup");
                java_state("ACL connected; BTstack is completing A2DP setup");
            } else {
                char line[96];
                snprintf(line, sizeof(line), "BTstack ACL connection failed: status=0x%02X", status);
                nssc_log(line);
                g_connection_handle = HCI_CON_HANDLE_INVALID;
                g_a2dp_cid = 0;
                atomic_store(&g_connection_busy, 0);
                java_state("Bluetooth connection failed; ready to retry");
            }
        }
    } else if (event == HCI_EVENT_USER_CONFIRMATION_REQUEST && size >= 12) {
        uint32_t numeric = hci_event_user_confirmation_request_get_numeric_value(packet);
        bd_addr_t address;
        hci_event_user_confirmation_request_get_bd_addr(packet, address);
        char line[112];
        snprintf(line, sizeof(line), "SSP confirmation requested (numeric=%06u); sending BTstack confirmation response", numeric);
        nssc_log(line);
        gap_ssp_confirmation_response(address);
        java_state("Bluetooth pairing: confirmation accepted by BTstack");
    } else if (event == HCI_EVENT_SIMPLE_PAIRING_COMPLETE && size >= 9) {
        uint8_t status = hci_event_simple_pairing_complete_get_status(packet);
        java_state(status == ERROR_CODE_SUCCESS ? "Bluetooth pairing complete" : "Bluetooth pairing failed");
        char line[80];
        snprintf(line, sizeof(line), "SSP pairing result: status=0x%02X", status);
        nssc_log(line);
    } else if (event == HCI_EVENT_DISCONNECTION_COMPLETE && size >= 6) {
        uint16_t disconnected_handle = little_endian_read_16(packet, 3);
        uint8_t reason = packet[5];
        if (disconnected_handle == g_connection_handle) {
            char line[112];
            snprintf(line, sizeof(line), "ACL disconnected handle=0x%04X reason=0x%02X", disconnected_handle, reason);
            nssc_log(line);
            g_connection_handle = HCI_CON_HANDLE_INVALID;
            g_a2dp_cid = 0;

            g_ssc_config_started = 0;
            g_remote_seid = 0;
            g_remote_ssc_caps = 0;
            g_streaming = 0;
            g_can_send_requested = 0;
            atomic_store(&g_media_mtu, 0);
            atomic_store(&g_connection_busy, 0);
            pthread_mutex_lock(&g_media_mutex);
            g_media_head = g_media_tail = g_media_count = 0;
            pthread_mutex_unlock(&g_media_mutex);
            java_state("disconnected; ready for a new connection");
        }
    } else if (event == GAP_EVENT_PAIRING_COMPLETE && size >= 11) {
        uint8_t status = gap_event_pairing_complete_get_status(packet);
        java_state(status == ERROR_CODE_SUCCESS ? "paired" : "pairing failed");
    }
}

static void *btstack_thread_main(void *unused) {
    (void)unused;
    nssc_log("NATIVE STAGE 1: entering BTstack POSIX runloop init");
    btstack_run_loop_init(btstack_run_loop_posix_get_instance());
    nssc_log("NATIVE STAGE 2: BTstack POSIX runloop initialised");
    memset(&g_rx_data_source, 0, sizeof(g_rx_data_source));
    btstack_run_loop_set_data_source_handler(&g_rx_data_source, dispatch_rx_packets);
    btstack_run_loop_add_data_source(&g_rx_data_source);
    btstack_run_loop_enable_data_source_callbacks(&g_rx_data_source, DATA_SOURCE_CALLBACK_POLL);
    atomic_store(&g_loop_ready, 1);
    java_state("BTstack runloop ready; initialising HCI");
    nssc_log("NATIVE STAGE 3: entering hci_init");
    hci_init(&nssc_transport, NULL);
    nssc_log("NATIVE STAGE 4: hci_init returned");
    nssc_log("NATIVE STAGE 5: registering persistent app-private link-key database");
    hci_set_link_key_db(nssc_link_key_db_instance());
    nssc_log("NATIVE STAGE 6: persistent link-key database registered");
    g_hci_event_registration.callback = &hci_event_handler;
    hci_add_event_handler(&g_hci_event_registration);
    nssc_log("BTstack host initialising; legacy protocol backend must be stopped");
    nssc_log("NATIVE STAGE 7: entering HCI power-on");
    int status = hci_power_control(HCI_POWER_ON);
    nssc_log("NATIVE STAGE 8: HCI power-on returned");
    char line[96]; snprintf(line, sizeof(line), "BTstack HCI_POWER_ON returned %d", status);
    nssc_log(line);
    java_state(status == ERROR_CODE_SUCCESS ? "BTstack HCI power-on requested; waiting for controller" :
               "BTstack HCI power-on request failed");
    btstack_run_loop_execute();
    hci_power_control(HCI_POWER_OFF);
    btstack_run_loop_remove_data_source(&g_rx_data_source);
    atomic_store(&g_loop_ready, 0);
    nssc_log("BTstack host stopped");
    atomic_store(&g_running, 0);
    return NULL;
}

static void clear_jni_backend(JNIEnv *env) {
    if (g_backend) (*env)->DeleteGlobalRef(env, g_backend);
    g_backend = NULL;
    g_send_method = NULL;
    g_log_method = NULL;
    g_device_method = NULL;
    g_state_method = NULL;
    g_stream_method = NULL;
    g_remote_command_method = NULL;
    g_vm = NULL;
}

JNIEXPORT jint JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeStart(JNIEnv *env, jobject thiz, jstring storage_directory) {
    int expected = 0;
    if (!atomic_compare_exchange_strong(&g_started, &expected, -1)) {
        return expected == 1 ? 1 : 0;
    }
    if ((*env)->GetJavaVM(env, &g_vm) != JNI_OK) {
        atomic_store(&g_started, 0);
        return 0;
    }
    if (!storage_directory) { atomic_store(&g_started, 0); return 0; }
    const char *storage_path = (*env)->GetStringUTFChars(env, storage_directory, NULL);
    if (!storage_path) { atomic_store(&g_started, 0); return 0; }
    nssc_link_key_db_set_path(storage_path);
    (*env)->ReleaseStringUTFChars(env, storage_directory, storage_path);
    g_backend = (*env)->NewGlobalRef(env, thiz);
    if (!g_backend || (*env)->ExceptionCheck(env)) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        clear_jni_backend(env);
        atomic_store(&g_started, 0);
        return 0;
    }
    jclass cls = (*env)->GetObjectClass(env, thiz);
    if (!cls || (*env)->ExceptionCheck(env)) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        clear_jni_backend(env);
        atomic_store(&g_started, 0);
        return 0;
    }
    g_send_method = (*env)->GetMethodID(env, cls, "onNativeSend", "(I[B)Z");
    g_log_method = (*env)->GetMethodID(env, cls, "onNativeLog", "(Ljava/lang/String;)V");
    g_device_method = (*env)->GetMethodID(env, cls, "onNativeDevice", "(Ljava/lang/String;Ljava/lang/String;I)V");
    g_state_method = (*env)->GetMethodID(env, cls, "onNativeState", "(Ljava/lang/String;)V");
    g_stream_method = (*env)->GetMethodID(env, cls, "onNativeStreamStarted", "(I)V");
    g_remote_command_method = (*env)->GetMethodID(env, cls, "onNativeRemoteCommand", "(IZ)V");
    (*env)->DeleteLocalRef(env, cls);
    if ((*env)->ExceptionCheck(env) || !g_send_method || !g_log_method ||
        !g_device_method || !g_state_method || !g_stream_method ||
        !g_remote_command_method) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        clear_jni_backend(env);
        atomic_store(&g_started, 0);
        return 0;
    }
    atomic_store(&g_profile_ready, 0);
    atomic_store(&g_loop_ready, 0);
    atomic_store(&g_running, 1);
    if (pthread_create(&g_thread, NULL, btstack_thread_main, NULL) != 0) {
        atomic_store(&g_running, 0);
        clear_jni_backend(env);
        atomic_store(&g_started, 0);
        return 0;
    }
    atomic_store(&g_started, 1);
    return 1;
}

JNIEXPORT void JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeOnPacket(
        JNIEnv *env, jobject thiz, jint packet_type, jbyteArray data) {
    (void)thiz;
    if (!atomic_load(&g_running) || !data) return;
    jsize size = (*env)->GetArrayLength(env, data);
    if (size <= 0 || size > 65535) return;
    packet_node_t *node = (packet_node_t *)malloc(sizeof(packet_node_t) + (size_t)size);
    if (!node) return;
    node->next = NULL; node->type = (uint8_t)packet_type; node->size = (uint16_t)size;
    (*env)->GetByteArrayRegion(env, data, 0, size, (jbyte *)node->bytes);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); free(node); return; }
    pthread_mutex_lock(&g_queue_mutex);
    if (g_queue_tail) g_queue_tail->next = node; else g_queue_head = node;
    g_queue_tail = node;
    pthread_mutex_unlock(&g_queue_mutex);
    if (atomic_load(&g_loop_ready)) btstack_run_loop_poll_data_sources_from_irq();
}

// Called only after UsbHciManager confirms a successful physical USB OUT transfer.
JNIEXPORT void JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeTransportPacketSent(
        JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    if (!atomic_load(&g_running) || !atomic_load(&g_loop_ready)) return;
    static const uint8_t event_packet[] = { 0x6E, 0x00 }; // HCI_EVENT_TRANSPORT_PACKET_SENT
    packet_node_t *node = (packet_node_t *)malloc(sizeof(packet_node_t) + sizeof(event_packet));
    if (!node) return;
    node->next = NULL;
    node->type = 0x04; // HCI_EVENT_PACKET
    node->size = sizeof(event_packet);
    memcpy(node->bytes, event_packet, sizeof(event_packet));
    pthread_mutex_lock(&g_queue_mutex);
    if (g_queue_tail) g_queue_tail->next = node; else g_queue_head = node;
    g_queue_tail = node;
    pthread_mutex_unlock(&g_queue_mutex);
    btstack_run_loop_poll_data_sources_from_irq();
}

JNIEXPORT void JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeStop(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    if (!atomic_load(&g_started)) return;
    while (atomic_load(&g_running) && !atomic_load(&g_loop_ready)) usleep(1000);
    if (atomic_load(&g_loop_ready)) {
        btstack_run_loop_trigger_exit();
        btstack_run_loop_poll_data_sources_from_irq();
    }
    pthread_join(g_thread, NULL);
    atomic_store(&g_started, 0);
    JNIEnv *current = NULL;
    if (g_vm && g_backend && (*g_vm)->GetEnv(g_vm, (void **)&current, JNI_VERSION_1_6) == JNI_OK)
        (*current)->DeleteGlobalRef(current, g_backend);
    g_backend = NULL; g_send_method = NULL; g_log_method = NULL; g_device_method = NULL; g_state_method = NULL; g_stream_method = NULL;
    g_remote_command_method = NULL;
    pthread_mutex_lock(&g_queue_mutex);
    while (g_queue_head) { packet_node_t *node = g_queue_head; g_queue_head = node->next; free(node); }
    g_queue_tail = NULL;
    pthread_mutex_unlock(&g_queue_mutex);
    atomic_store(&g_connection_busy, 0);

    g_connection_handle = HCI_CON_HANDLE_INVALID;
    g_a2dp_cid = 0;
    g_streaming = 0;
    atomic_store(&g_media_mtu, 0);
}

JNIEXPORT jint JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeStartInquiry(JNIEnv *env, jobject thiz, jint duration) {
    (void)env; (void)thiz;
    if (!atomic_load(&g_running) || !atomic_load(&g_loop_ready) || !atomic_load(&g_profile_ready)) return 0;
    if (duration < 1) duration = 1;
    if (duration > 20) duration = 20;
    g_inquiry_duration = (uint8_t)duration;
    schedule_api(1);
    return 1;
}
JNIEXPORT void JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeStopInquiry(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    if (atomic_load(&g_running)) schedule_api(2);
}
JNIEXPORT jint JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeConnect(JNIEnv *env, jobject thiz, jstring address) {
    (void)thiz;
    if (!atomic_load(&g_running) || !atomic_load(&g_profile_ready) || !address) return 0;
    const char *s = (*env)->GetStringUTFChars(env, address, NULL);
    if (!s) return 0;
    unsigned v[6];
    int parsed = sscanf(s, "%02x:%02x:%02x:%02x:%02x:%02x",
        &v[5], &v[4], &v[3], &v[2], &v[1], &v[0]);
    (*env)->ReleaseStringUTFChars(env, address, s);
    if (parsed != 6) return 0;
    int expected = 0;
    if (!atomic_compare_exchange_strong(&g_connection_busy, &expected, 1)) {
        nssc_log("Connect request ignored: a Bluetooth connection is already in progress or active");
        return 0;
    }
    for (int i = 0; i < 6; i++) g_connect_addr[i] = (uint8_t)v[i];
    schedule_api(3);
    return 1;
}
JNIEXPORT void JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeSetCodecMode(JNIEnv *env, jobject thiz, jint mode) {
    (void)env; (void)thiz;
    if (mode == 0x20 || mode == 0x10 || mode == 0x04 || mode == 0x02) g_requested_mode = (uint8_t)mode;
}

JNIEXPORT jint JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeQueueMedia(
        JNIEnv *env, jobject thiz, jbyteArray payload, jint timestamp, jint marker) {
    (void)thiz;
    if (!g_streaming || !payload) return 0;
    jsize len = (*env)->GetArrayLength(env, payload);
    if (len <= 0 || len > MEDIA_PACKET_MAX || len > g_media_mtu) return 0;
    pthread_mutex_lock(&g_media_mutex);
    if (g_media_count >= MEDIA_QUEUE_SLOTS) {
        pthread_mutex_unlock(&g_media_mutex);
        return 0;
    }
    media_slot_t *slot = &g_media_queue[g_media_tail];
    slot->len = (uint16_t)len;
    slot->timestamp = (uint32_t)timestamp;
    slot->marker = marker ? 1 : 0;
    (*env)->GetByteArrayRegion(env, payload, 0, len, (jbyte *)slot->data);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        pthread_mutex_unlock(&g_media_mutex);
        return 0;
    }
    g_media_tail = (g_media_tail + 1) % MEDIA_QUEUE_SLOTS;
    g_media_count++;
    pthread_mutex_unlock(&g_media_mutex);
    schedule_api(5);
    return 1;
}

JNIEXPORT jint JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeMediaQueueDepth(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_media_mutex);
    int depth = (int)g_media_count;
    pthread_mutex_unlock(&g_media_mutex);
    return (jint)depth;
}

JNIEXPORT void JNICALL Java_com_ssc_transmitter_BtstackBackend_nativeDisconnect(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    if (atomic_load(&g_running)) schedule_api(4);
}
