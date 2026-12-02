#include "bound_socket.h"
#include "usb_transport.h"

#include <android/log.h>
#include <errno.h>
#include <jni.h>
#include <libpict.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "app.h"
#include "fuji.h"
#include "fujiptp.h"

#define LOG_TAG "FujiJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

/* Must match struct PtpCommPriv in third_party/libfuji/libpict/src/ip.c */
typedef struct FujiIpCommPrivCompat {
    int fd;
    int evfd;
    int vidfd;
    FILE *dump;
} FujiIpCommPrivCompat;

typedef enum FujiTransportKind {
    TRANSPORT_NONE = 0,
    TRANSPORT_IP = 1,
    TRANSPORT_USB = 2,
} FujiTransportKind;

typedef struct FujiSessionContext {
    FujiTransportKind transport;
    struct PtpRuntime *rt;
    int64_t net_handle;
    int io_timeout_ms;
    bool session_open;
    bool resize_for_mobile;
    bool supports_camera_resize;
    volatile sig_atomic_t cancel_flag;
    char camera_name[64];
    char last_diag[256];
} FujiSessionContext;

/* Cached JNI references for NativeObjectInfo construction */
static jclass g_object_info_cls = NULL;
static jmethodID g_object_info_ctor = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    signal(SIGPIPE, SIG_IGN);

    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || env == NULL) {
        return JNI_ERR;
    }

    jclass local_cls = (*env)->FindClass(env, "com/fujimanager/nativeptp/NativeObjectInfo");
    if (local_cls != NULL) {
        g_object_info_cls = (jclass)(*env)->NewGlobalRef(env, local_cls);
        g_object_info_ctor = (*env)->GetMethodID(
            env,
            g_object_info_cls,
            "<init>",
            "(IIIJLjava/lang/String;Ljava/lang/String;III)V"
        );
        (*env)->DeleteLocalRef(env, local_cls);
    }

    return JNI_VERSION_1_6;
}

/* ---------------------------------------------------------------------------
 * Helpers
 * --------------------------------------------------------------------------- */

static FujiSessionContext *from_handle(jlong session_ptr) {
    if (session_ptr == 0) {
        return NULL;
    }
    return (FujiSessionContext *)(uintptr_t)session_ptr;
}

static int jni_extra_socket_settings(struct PtpRuntime *r, int sockfd) {
    if (r == NULL || r->userdata == NULL) {
        return 0;
    }
    FujiSessionContext *ctx = (FujiSessionContext *)r->userdata;
    if (ctx->net_handle != 0) {
        return bind_socket_to_network(sockfd, ctx->net_handle);
    }
    return 0;
}

static void sanitize_ascii_string(char *dst, const char *src, size_t dst_size) {
    if (dst_size == 0) {
        return;
    }
    if (src == NULL) {
        dst[0] = '\0';
        return;
    }
    size_t i = 0;
    for (; i + 1 < dst_size && src[i] != '\0'; i++) {
        unsigned char c = (unsigned char)src[i];
        dst[i] = (c >= 0x20 && c <= 0x7E) ? (char)c : '_';
    }
    dst[i] = '\0';
}

static void set_diag_v(FujiSessionContext *ctx, const char *fmt, va_list args) {
    if (ctx == NULL || fmt == NULL) {
        return;
    }
    char raw[sizeof(ctx->last_diag)];
    vsnprintf(raw, sizeof(raw), fmt, args);
    for (size_t i = 0; raw[i] != '\0'; i++) {
        if (raw[i] == '\n' || raw[i] == '\r') {
            raw[i] = ' ';
        }
    }
    snprintf(ctx->last_diag, sizeof(ctx->last_diag), "%s", raw);
}

static void set_diag(FujiSessionContext *ctx, const char *fmt, ...) {
    if (ctx == NULL || fmt == NULL) {
        return;
    }
    va_list args;
    va_start(args, fmt);
    set_diag_v(ctx, fmt, args);
    va_end(args);
}

static void record_ptp_failure(
    FujiSessionContext *ctx,
    const char *op_name,
    uint16_t opcode,
    int rc
) {
    if (ctx == NULL) {
        return;
    }
    uint16_t resp = 0;
    if (rc == PTP_CHECK_CODE && ctx->rt != NULL && ctx->rt->data != NULL &&
        ctx->rt->data_filled_length >= 12) {
        resp = (uint16_t)ptp_get_return_code(ctx->rt);
    }
    set_diag(
        ctx,
        "%s failed: opcode=0x%04X rc=%d ptp_resp=0x%04X",
        op_name != NULL ? op_name : "ptp",
        (unsigned int)opcode,
        rc,
        (unsigned int)resp
    );
}

static void free_fuji_priv(struct PtpRuntime *rt) {
    if (rt == NULL || rt->priv == NULL) {
        return;
    }
    fujipriv_t *fuji = rt->priv;
    if (fuji->cards[0].object_handle_list != NULL) {
        free(fuji->cards[0].object_handle_list);
        fuji->cards[0].object_handle_list = NULL;
    }
    if (fuji->cards[1].object_handle_list != NULL) {
        free(fuji->cards[1].object_handle_list);
        fuji->cards[1].object_handle_list = NULL;
    }
    struct FujiPropDescList *list = &fuji->prop_desc_list;
    if (list->items != NULL) {
        for (unsigned int i = 0; i < list->length; i++) {
            free(list->items[i]);
        }
        free(list->items);
        list->items = NULL;
        list->length = 0;
    }
    free(fuji);
    rt->priv = NULL;
}

static void free_ptp_avail_list(struct PtpRuntime *rt) {
    if (rt == NULL || rt->avail == NULL) {
        return;
    }
    struct PtpPropAvail *cur = rt->avail;
    while (cur->prev != NULL) {
        cur = (struct PtpPropAvail *)cur->prev;
    }
    while (cur != NULL) {
        struct PtpPropAvail *next = (struct PtpPropAvail *)cur->next;
        if (cur->data != NULL) {
            free(cur->data);
        }
        free(cur);
        cur = next;
    }
    rt->avail = NULL;
}

static void detach_active_transport(FujiSessionContext *ctx) {
    if (ctx == NULL || ctx->rt == NULL) {
        return;
    }
    if (ctx->transport == TRANSPORT_IP) {
        ptpip_device_close(ctx->rt);
    } else if (ctx->transport == TRANSPORT_USB) {
        usb_transport_detach(ctx->rt);
    }
    ctx->transport = TRANSPORT_NONE;
}

static void reset_session_transport_state(FujiSessionContext *ctx) {
    if (ctx == NULL || ctx->rt == NULL) {
        return;
    }
    struct PtpRuntime *rt = ctx->rt;

    detach_active_transport(ctx);

    free_fuji_priv(rt);
    fuji_reset_ptp(rt);
    rt->userdata = ctx;
    rt->set_extra_socket_settings = jni_extra_socket_settings;
    ctx->session_open = false;
    ctx->cancel_flag = 0;
}

/* ---------------------------------------------------------------------------
 * Required libfuji / libpict frontend callbacks
 * --------------------------------------------------------------------------- */

void ptp_verbose_log(struct PtpRuntime *r, const char *fmt, ...) {
    (void)r;
    va_list args;
    va_start(args, fmt);
    __android_log_vprint(ANDROID_LOG_DEBUG, LOG_TAG, fmt, args);
    va_end(args);
}

void ptp_error_log(struct PtpRuntime *r, const char *fmt, ...) {
    va_list args;
    va_start(args, fmt);
    if (r != NULL && r->userdata != NULL) {
        va_list copy;
        va_copy(copy, args);
        set_diag_v((FujiSessionContext *)r->userdata, fmt, copy);
        va_end(copy);
    }
    __android_log_vprint(ANDROID_LOG_ERROR, LOG_TAG, fmt, args);
    va_end(args);
}

__attribute__((noreturn))
void ptp_panic(const char *fmt, ...) {
    va_list args;
    va_start(args, fmt);
    __android_log_vprint(ANDROID_LOG_FATAL, LOG_TAG, fmt, args);
    va_end(args);
    abort();
}

void plat_dbg(char *fmt, ...) {
    va_list args;
    va_start(args, fmt);
    __android_log_vprint(ANDROID_LOG_DEBUG, LOG_TAG, fmt, args);
    va_end(args);
}

void app_print(struct PtpRuntime *r, char *fmt, ...) {
    (void)r;
    va_list args;
    va_start(args, fmt);
    __android_log_vprint(ANDROID_LOG_INFO, LOG_TAG, fmt, args);
    va_end(args);
}

void app_send_cam_name(struct PtpRuntime *r, const char *name) {
    if (r == NULL || r->userdata == NULL || name == NULL) {
        return;
    }
    FujiSessionContext *ctx = (FujiSessionContext *)r->userdata;
    sanitize_ascii_string(ctx->camera_name, name, sizeof(ctx->camera_name));
    LOGI("Camera name: %s", ctx->camera_name);
}

void app_update_storage_info(struct PtpRuntime *r) {
    (void)r;
}

void app_report_download_speed(struct PtpRuntime *r, long time, size_t size) {
    (void)r;
    (void)time;
    (void)size;
}

int app_check_thread_cancel(struct PtpRuntime *r) {
    if (r == NULL) {
        return 1;
    }
    if (r->io_kill_switch) {
        return 1;
    }
    if (r->userdata != NULL) {
        FujiSessionContext *ctx = (FujiSessionContext *)r->userdata;
        if (ctx->cancel_flag) {
            return 1;
        }
    }
    return 0;
}

int plat_update_object_info(struct PtpRuntime *r, int handle, const struct PtpObjectInfo *oi) {
    (void)r;
    (void)handle;
    (void)oi;
    return 0;
}

int app_ptp_download_file(
    struct PtpRuntime *r,
    struct PtpObjectInfo *oi,
    int object_id,
    unsigned int max_chunk_size,
    int index
) {
    (void)r;
    (void)oi;
    (void)object_id;
    (void)max_chunk_size;
    (void)index;
    return 0;
}

int app_queue_file_for_download(struct PtpRuntime *r, int object_id) {
    (void)r;
    (void)object_id;
    return 0;
}

/* ---------------------------------------------------------------------------
 * JNI Implementation: com.fujimanager.nativeptp.FujiNativeBridge
 * --------------------------------------------------------------------------- */

JNIEXPORT jlong JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeCreate(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = (FujiSessionContext *)calloc(1, sizeof(FujiSessionContext));
    if (ctx == NULL) {
        LOGE("Failed to allocate FujiSessionContext");
        return 0;
    }

    ctx->rt = fuji_ptp_new(PTP_IP_USB);
    if (ctx->rt == NULL) {
        LOGE("fuji_ptp_new failed");
        free(ctx);
        return 0;
    }

    ctx->transport = TRANSPORT_NONE;
    ctx->rt->userdata = ctx;
    ctx->rt->set_extra_socket_settings = jni_extra_socket_settings;

    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT void JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeDestroy(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL) {
        return;
    }

    struct PtpRuntime *rt = ctx->rt;
    if (rt != NULL) {
        detach_active_transport(ctx);
        free_fuji_priv(rt);
        if (rt->di != NULL) {
            free(rt->di);
            rt->di = NULL;
        }
        free_ptp_avail_list(rt);
        if (rt->mutex != NULL) {
            pthread_mutex_destroy(rt->mutex);
            free(rt->mutex);
            rt->mutex = NULL;
        }
        ptp_close(rt);
        ctx->rt = NULL;
    }

    free(ctx);
}

JNIEXPORT jboolean JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeConnectIp(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jstring ip,
    jint port,
    jlong net_handle,
    jint connect_timeout_ms,
    jint io_timeout_ms
) {
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL || ip == NULL) {
        return JNI_FALSE;
    }

    const char *ip_utf = (*env)->GetStringUTFChars(env, ip, NULL);
    if (ip_utf == NULL) {
        return JNI_FALSE;
    }

    reset_session_transport_state(ctx);

    ctx->net_handle = (int64_t)net_handle;
    ctx->io_timeout_ms = io_timeout_ms > 0 ? (int)io_timeout_ms : 6000;
    ctx->last_diag[0] = '\0';

    int64_t start_ms = fuji_monotonic_ms();
    int sock_fd = connect_bound_tcp_socket(
        ip_utf,
        (int)port,
        ctx->net_handle,
        (int)connect_timeout_ms,
        ctx->io_timeout_ms
    );
    int64_t elapsed_ms = fuji_monotonic_ms() - start_ms;

    if (sock_fd < 0) {
        set_diag(
            ctx,
            "connect_bound_tcp_socket(%s:%d, net=%lld) failed after %lld ms",
            ip_utf,
            (int)port,
            (long long)ctx->net_handle,
            (long long)elapsed_ms
        );
        (*env)->ReleaseStringUTFChars(env, ip, ip_utf);
        return JNI_FALSE;
    }

    set_diag(
        ctx,
        "connect_bound_tcp_socket(%s:%d, net=%lld) ok in %lld ms (fd=%d)",
        ip_utf,
        (int)port,
        (long long)ctx->net_handle,
        (long long)elapsed_ms,
        sock_fd
    );

    struct PtpRuntime *rt = ctx->rt;
    if (rt->comm_priv == NULL) {
        rt->comm_priv = calloc(1, sizeof(FujiIpCommPrivCompat));
        if (rt->comm_priv == NULL) {
            close(sock_fd);
            (*env)->ReleaseStringUTFChars(env, ip, ip_utf);
            return JNI_FALSE;
        }
    }

    FujiIpCommPrivCompat *comm = (FujiIpCommPrivCompat *)rt->comm_priv;
    memset(comm, 0, sizeof(*comm));
    comm->fd = sock_fd;

    ctx->transport = TRANSPORT_IP;

    rt->connection_type = PTP_IP_USB;
    rt->max_packet_size = 0xffff;
    rt->io_kill_switch = 0;
    rt->operation_kill_switch = 0;

    fujipriv_t *fuji = fuji_get(rt);
    if (fuji != NULL) {
        snprintf(fuji->ip_address, sizeof(fuji->ip_address), "%s", ip_utf);
        fuji->transport = FUJI_FEATURE_XAPP_WIRELESS_COMM;
    }

    (*env)->ReleaseStringUTFChars(env, ip, ip_utf);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeConnectUsb(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jint usb_fd,
    jint bulk_in_ep,
    jint bulk_out_ep,
    jint int_in_ep,
    jint max_packet_size
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL) {
        return JNI_FALSE;
    }

    reset_session_transport_state(ctx);
    ctx->last_diag[0] = '\0';

    int rc = usb_transport_attach(
        ctx->rt,
        (int)usb_fd,
        (int)bulk_in_ep,
        (int)bulk_out_ep,
        (int)int_in_ep,
        (int)max_packet_size,
        6000
    );
    if (rc != PTP_OK) {
        set_diag(ctx, "usb_transport_attach failed: rc=%d (fd=%d)", rc, (int)usb_fd);
        return JNI_FALSE;
    }

    set_diag(
        ctx,
        "usb_transport_attach ok (fd=%d in=0x%02X out=0x%02X int=0x%02X maxPkt=%d)",
        (int)usb_fd,
        (int)bulk_in_ep,
        (int)bulk_out_ep,
        (int)int_in_ep,
        (int)max_packet_size
    );

    ctx->transport = TRANSPORT_USB;

    fujipriv_t *fuji = fuji_get(ctx->rt);
    if (fuji != NULL) {
        fuji->transport = FUJI_FEATURE_USB;
    }

    return JNI_TRUE;
}

static int configure_xapp_card_for_slot(struct PtpRuntime *rt, int slot_id) {
    if (rt == NULL) {
        return PTP_RUNTIME_ERR;
    }
    fujipriv_t *fuji = fuji_get(rt);
    if (fuji == NULL) {
        return PTP_RUNTIME_ERR;
    }

    int target_slot = slot_id > 0 ? slot_id : 1;
    uint8_t dat = (uint8_t)target_slot;
    int rc = ptp_set_prop_value_data(rt, PTP_DPC_FUJI_StorageID_D244, &dat, sizeof(dat));
    if (rc != 0 && rc != PTP_CHECK_CODE) {
        return rc;
    }
    fuji->card_id = target_slot;

    rc = ptp_set_prop_value16(rt, PTP_DPC_FUJI_CompressSmall_D226, 0);
    if (rc != 0 && rc != PTP_CHECK_CODE) {
        return rc;
    }
    rc = ptp_set_prop_value16(rt, PTP_DPC_FUJI_EnableCorrectFileSize_D227, 0);
    if (rc != 0 && rc != PTP_CHECK_CODE) {
        return rc;
    }

    /* Conferma StorageID attivo come in fuji_config_card() */
    ptp_get_prop_value(rt, PTP_DPC_FUJI_StorageID_D244);

    /* GetPreviewObjectInfo / GetPreviewThumb sono opzionali al cambio slot:
     * su X-T5 possono restituire PTP_CHECK_CODE (2009), ma D620/D621 restano validi. */
    struct PtpCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.code = PTP_OC_FUJI_GetPreviewObjectInfo;
    cmd.param_length = 1;
    cmd.params[0] = 0x10000001u;
    rc = ptp_send(rt, &cmd);
    if (rc == 0) {
        memset(&cmd, 0, sizeof(cmd));
        cmd.code = PTP_OC_FUJI_GetPreviewThumb;
        cmd.param_length = 1;
        cmd.params[0] = 0x10000001u;
        ptp_send(rt, &cmd);
    } else if (rc != PTP_CHECK_CODE) {
        return rc;
    }

    memset(&cmd, 0, sizeof(cmd));
    cmd.code = PTP_OC_FUJI_GetFilterProps;
    cmd.param_length = 0;
    rc = ptp_send(rt, &cmd);
    if (rc != 0 && rc != PTP_CHECK_CODE) {
        return rc;
    }

    rc = ptp_get_prop_value(rt, PTP_DPC_FUJI_Unknown_D22B);
    if (rc != 0 && rc != PTP_CHECK_CODE) {
        return rc;
    }

    memset(&cmd, 0, sizeof(cmd));
    cmd.code = PTP_OC_FUJI_GetImageImportDates;
    cmd.param_length = 2;
    cmd.params[0] = 0;
    cmd.params[1] = 30000;
    rc = ptp_send(rt, &cmd);
    if (rc != 0 && rc != PTP_CHECK_CODE) {
        return rc;
    }

    rc = ptp_get_prop_value(rt, PTP_DPC_FUJI_FilteredObjectCount_D620);
    if (rc != 0 && rc != PTP_CHECK_CODE) {
        return rc;
    }

    ptp_mutex_lock(rt);
    rc = ptp_get_prop_value(rt, PTP_DPC_FUJI_FilteredObjectHandles_D621);
    if (rc != 0) {
        ptp_mutex_unlock(rt);
        return rc;
    }

    uint32_t n = 0;
    unsigned int len = 0;
    ptp_read_u32(ptp_get_payload(rt), &n);
    struct FujiCard *card = fuji_get_card(rt);
    if (card != NULL) {
        card->n_available_objects = n;
        if (card->object_handle_list != NULL) {
            free(card->object_handle_list);
            card->object_handle_list = NULL;
        }
        if (n > 0) {
            card->object_handle_list = (uint32_t *)malloc(sizeof(uint32_t) * n);
            if (card->object_handle_list != NULL) {
                ptp_read_uint32_array_s(
                    ptp_get_payload(rt),
                    ptp_get_payload(rt) + ptp_get_payload_length(rt),
                    card->object_handle_list,
                    n,
                    &len
                );
            } else {
                card->n_available_objects = 0;
            }
        }
    }
    ptp_mutex_unlock(rt);

    if (card != NULL && card->n_available_objects == 0) {
        struct PtpArray *arr = NULL;
        int std_rc = ptp_get_object_handles(rt, -1, 0x0, 0x0, &arr);
        if (std_rc == 0 && arr != NULL) {
            if (arr->length > 0) {
                card->object_handle_list = (uint32_t *)malloc(sizeof(uint32_t) * arr->length);
                if (card->object_handle_list != NULL) {
                    memcpy(card->object_handle_list, arr->data, sizeof(uint32_t) * arr->length);
                    card->n_available_objects = arr->length;
                }
            }
            free(arr);
        } else if (arr != NULL) {
            free(arr);
        }
    }
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeOpenSessionAndInit(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jboolean is_usb_mode,
    jboolean resize_for_mobile
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL) {
        return JNI_FALSE;
    }

    struct PtpRuntime *rt = ctx->rt;
    fujipriv_t *fuji = fuji_get(rt);
    if (fuji == NULL) {
        return JNI_FALSE;
    }

    if (is_usb_mode == JNI_TRUE) {
        if (ctx->transport != TRANSPORT_USB) {
            set_diag(ctx, "nativeOpenSessionAndInit(usb=true) without USB transport");
            LOGE("nativeOpenSessionAndInit(usb=true) called without USB transport");
            return JNI_FALSE;
        }
        ctx->resize_for_mobile = false;
        fuji->compress_images_for_smartphone = false;

        int rc = fujiusb_setup(rt);
        /* Upstream libfuji bug: USB Card Reader sets transport but leaves rc == PTP_CHECK_CODE */
        if (rc == PTP_CHECK_CODE && fuji->transport == FUJI_FEATURE_USB_CARD_READER) {
            rc = 0;
        }
        if (rc != 0) {
            record_ptp_failure(ctx, "fujiusb_setup", PTP_OC_OpenSession, rc);
            LOGE("fujiusb_setup failed: rc=%d (%s)", rc, ctx->last_diag);
            return JNI_FALSE;
        }
        set_diag(ctx, "fujiusb_setup ok (transport=%d)", fuji->transport);
        ctx->session_open = true;
        return JNI_TRUE;
    }

    if (ctx->transport != TRANSPORT_IP) {
        set_diag(ctx, "nativeOpenSessionAndInit(usb=false) without IP transport");
        LOGE("nativeOpenSessionAndInit(usb=false) called without IP transport");
        return JNI_FALSE;
    }

    ctx->resize_for_mobile = (resize_for_mobile == JNI_TRUE);
    fuji->compress_images_for_smartphone = ctx->resize_for_mobile;

    int rc = fuji_setup(rt, "FujiManager");
    if (rc != 0) {
        record_ptp_failure(ctx, "fuji_setup", PTP_OC_OpenSession, rc);
        LOGE("fuji_setup failed: rc=%d (%s)", rc, ctx->last_diag);
        return JNI_FALSE;
    }

    ctx->session_open = true;
    ctx->supports_camera_resize = true;

    struct FujiCard *active_card = fuji_get_card(rt);
    if (fuji->transport == FUJI_FEATURE_XAPP_WIRELESS_COMM &&
        (active_card == NULL || active_card->n_available_objects == 0) &&
        fuji->num_objects <= 0) {
        int current_slot = fuji->card_id > 0 ? fuji->card_id : 1;
        int cfg_rc = configure_xapp_card_for_slot(rt, current_slot);
        LOGI("Configured XApp active slot %d (rc=%d)", current_slot, cfg_rc);
        active_card = fuji_get_card(rt);

        if ((active_card == NULL || active_card->n_available_objects == 0) &&
            fuji->num_objects <= 0 &&
            fuji->cards[1].id != 0 &&
            fuji->cards[1].id != fuji->card_id) {
            int alt_slot = fuji->cards[1].id;
            int sw_rc = configure_xapp_card_for_slot(rt, alt_slot);
            LOGI("Auto-switched XApp card slot to %d (rc=%d)", alt_slot, sw_rc);
            active_card = fuji_get_card(rt);
        }
    }

    set_diag(
        ctx,
        "fuji_setup ok (tr=%d state=%d numObj=%d cardId=%d cardN=%u c0=%d c1=%d cam=%s)",
        fuji->transport,
        fuji->camera_state,
        fuji->num_objects,
        fuji->card_id,
        active_card != NULL ? active_card->n_available_objects : 0u,
        fuji->cards[0].id,
        fuji->cards[1].id,
        ctx->camera_name
    );

    if (fuji->transport == FUJI_FEATURE_XAPP_WIRELESS_COMM) {
        uint16_t val = ctx->resize_for_mobile ? 1 : 2;
        int prop_rc = ptp_set_prop_value16(rt, PTP_DPC_FUJI_CompressSmall_D226, val);
        if (prop_rc == PTP_CHECK_CODE) {
            ctx->supports_camera_resize = false;
            LOGW("Initial CompressSmall_D226=%u unsupported (PTP_CHECK_CODE)", val);
            record_ptp_failure(ctx, "CompressSmall_D226_init_unsupported", PTP_OC_SetDevicePropValue, prop_rc);
        } else if (prop_rc != 0) {
            LOGW("Initial CompressSmall_D226=%u returned %d", val, prop_rc);
            record_ptp_failure(ctx, "CompressSmall_D226_init", PTP_OC_SetDevicePropValue, prop_rc);
        }
    } else if (fuji->transport == FUJI_FEATURE_WIRELESS_COMM) {
        uint16_t file_size_flag = ctx->resize_for_mobile ? 0 : 1;
        int prop_rc = ptp_set_prop_value16(rt, PTP_DPC_FUJI_EnableCorrectFileSize_D227, file_size_flag);
        if (prop_rc == PTP_CHECK_CODE) {
            ctx->supports_camera_resize = false;
            LOGW("Initial EnableCorrectFileSize_D227=%u unsupported (PTP_CHECK_CODE)", file_size_flag);
            record_ptp_failure(ctx, "EnableCorrectFileSize_D227_init_unsupported", PTP_OC_SetDevicePropValue, prop_rc);
        }
    }

    return JNI_TRUE;
}

#define RESIZE_STATUS_OK 0
#define RESIZE_STATUS_UNSUPPORTED 1
#define RESIZE_STATUS_ERROR (-1)

static jint set_resize_mode_internal(FujiSessionContext *ctx, jboolean enabled) {
    if (ctx == NULL || ctx->rt == NULL) {
        return RESIZE_STATUS_ERROR;
    }

    /* No-op sicuro su USB-C OTG: il downscale avviene localmente su Android */
    if (ctx->transport == TRANSPORT_USB) {
        ctx->resize_for_mobile = false;
        return RESIZE_STATUS_OK;
    }

    if (ctx->transport != TRANSPORT_IP) {
        return RESIZE_STATUS_ERROR;
    }

    struct PtpRuntime *rt = ctx->rt;
    fujipriv_t *fuji = fuji_get(rt);
    if (fuji == NULL) {
        return RESIZE_STATUS_ERROR;
    }

    ctx->resize_for_mobile = (enabled == JNI_TRUE);
    fuji->compress_images_for_smartphone = ctx->resize_for_mobile;

    if (!ctx->session_open || rt->io_kill_switch) {
        return RESIZE_STATUS_OK;
    }

    if (fuji->transport == FUJI_FEATURE_XAPP_WIRELESS_COMM) {
        uint16_t val = ctx->resize_for_mobile ? 1 : 2;
        int rc = ptp_set_prop_value16(rt, PTP_DPC_FUJI_CompressSmall_D226, val);
        if (rc == 0) {
            return RESIZE_STATUS_OK;
        }
        if (rc == PTP_CHECK_CODE) {
            ctx->supports_camera_resize = false;
            record_ptp_failure(ctx, "CompressSmall_D226_unsupported", PTP_OC_SetDevicePropValue, rc);
            LOGW("CompressSmall_D226 unsupported by camera (PTP_CHECK_CODE)");
            return RESIZE_STATUS_UNSUPPORTED;
        }
        record_ptp_failure(ctx, "CompressSmall_D226", PTP_OC_SetDevicePropValue, rc);
        LOGE("Failed setting CompressSmall_D226=%u: rc=%d", val, rc);
        return RESIZE_STATUS_ERROR;
    }

    if (fuji->transport == FUJI_FEATURE_WIRELESS_COMM) {
        uint16_t file_size_flag = ctx->resize_for_mobile ? 0 : 1;
        int rc = ptp_set_prop_value16(rt, PTP_DPC_FUJI_EnableCorrectFileSize_D227, file_size_flag);
        if (rc == 0) {
            return RESIZE_STATUS_OK;
        }
        if (rc == PTP_CHECK_CODE) {
            ctx->supports_camera_resize = false;
            record_ptp_failure(ctx, "EnableCorrectFileSize_D227_unsupported", PTP_OC_SetDevicePropValue, rc);
            LOGW("EnableCorrectFileSize_D227 unsupported by camera (PTP_CHECK_CODE)");
            return RESIZE_STATUS_UNSUPPORTED;
        }
        record_ptp_failure(ctx, "EnableCorrectFileSize_D227", PTP_OC_SetDevicePropValue, rc);
        LOGE("Failed setting EnableCorrectFileSize_D227=%u: rc=%d", file_size_flag, rc);
        return RESIZE_STATUS_ERROR;
    }

    return RESIZE_STATUS_UNSUPPORTED;
}

JNIEXPORT jboolean JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeSetResizeForMobile(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jboolean enabled
) {
    (void)env;
    (void)thiz;
    return set_resize_mode_internal(from_handle(session_ptr), enabled) >= 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeSetResizeModeStatus(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jboolean enabled
) {
    (void)env;
    (void)thiz;
    return set_resize_mode_internal(from_handle(session_ptr), enabled);
}

static jintArray build_reversed_jint_array(JNIEnv *env, const uint32_t *src, jsize count) {
    if (count <= 0 || src == NULL) {
        return (*env)->NewIntArray(env, 0);
    }
    jint *tmp = (jint *)malloc((size_t)count * sizeof(jint));
    if (tmp == NULL) {
        return NULL;
    }
    for (jsize i = 0; i < count; i++) {
        tmp[i] = (jint)src[i];
    }
    if (count >= 2 && (uint32_t)tmp[0] < (uint32_t)tmp[count - 1]) {
        for (jsize i = 0; i < count / 2; i++) {
            jint swap = tmp[i];
            tmp[i] = tmp[count - 1 - i];
            tmp[count - 1 - i] = swap;
        }
    }
    jintArray result = (*env)->NewIntArray(env, count);
    if (result != NULL) {
        (*env)->SetIntArrayRegion(env, result, 0, count, tmp);
    }
    free(tmp);
    return result;
}

JNIEXPORT jintArray JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeListObjectHandles(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL || !ctx->session_open) {
        return NULL;
    }

    struct PtpRuntime *rt = ctx->rt;
    fujipriv_t *fuji = fuji_get(rt);
    if (fuji == NULL) {
        return NULL;
    }

    if (ctx->transport == TRANSPORT_USB) {
        struct PtpArray *arr = NULL;
        int rc = ptp_get_object_handles(rt, -1, 0x0, 0x0, &arr);
        if (rc != 0 || arr == NULL) {
            record_ptp_failure(ctx, "GetObjectHandles_USB", PTP_OC_GetObjectHandles, rc);
            LOGE("USB ptp_get_object_handles failed: rc=%d", rc);
            if (arr != NULL) {
                free(arr);
            }
            return NULL;
        }
        jintArray result = build_reversed_jint_array(env, arr->data, (jsize)arr->length);
        free(arr);
        return result;
    }

    if (ctx->transport == TRANSPORT_IP) {
        struct FujiCard *card = fuji_get_card(rt);
        if (card != NULL && card->object_handle_list != NULL && card->n_available_objects > 0) {
            return build_reversed_jint_array(
                env,
                (const uint32_t *)card->object_handle_list,
                (jsize)card->n_available_objects
            );
        }
        int n = fuji->num_objects;
        if (n < 0 && card != NULL) {
            n = (int)card->n_available_objects;
        }
        if (n <= 0) {
            set_diag(
                ctx,
                "IP list empty (tr=%d state=%d numObj=%d cardId=%d cardN=%u)",
                fuji->transport,
                fuji->camera_state,
                fuji->num_objects,
                fuji->card_id,
                card != NULL ? card->n_available_objects : 0u
            );
            return (*env)->NewIntArray(env, 0);
        }
        jsize count = (jsize)n;
        jint *tmp = (jint *)malloc((size_t)count * sizeof(jint));
        if (tmp == NULL) {
            return NULL;
        }
        for (jsize i = 0; i < count; i++) {
            tmp[i] = (jint)(count - i);
        }
        jintArray result = (*env)->NewIntArray(env, count);
        if (result != NULL) {
            (*env)->SetIntArrayRegion(env, result, 0, count, tmp);
        }
        free(tmp);
        return result;
    }

    return NULL;
}

JNIEXPORT jobject JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeGetObjectInfo(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jint object_handle
) {
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL || !ctx->session_open ||
        g_object_info_cls == NULL || g_object_info_ctor == NULL) {
        return NULL;
    }

    struct PtpRuntime *rt = ctx->rt;
    struct PtpObjectInfo oi;
    memset(&oi, 0, sizeof(oi));

    ptp_mutex_lock(rt);
    int rc = ptp_get_object_info(rt, (uint32_t)object_handle, &oi);
    ptp_mutex_unlock(rt);

    if (rc != 0) {
        record_ptp_failure(ctx, "GetObjectInfo", PTP_OC_GetObjectInfo, rc);
        LOGW("ptp_get_object_info(handle=%d) failed: rc=%d", (int)object_handle, rc);
        return NULL;
    }

    char safe_filename[sizeof(oi.filename)];
    char safe_date[sizeof(oi.date_created)];
    sanitize_ascii_string(safe_filename, oi.filename, sizeof(safe_filename));
    sanitize_ascii_string(safe_date, oi.date_created, sizeof(safe_date));

    jstring j_filename = (*env)->NewStringUTF(env, safe_filename);
    jstring j_date = (*env)->NewStringUTF(env, safe_date);
    if (j_filename == NULL || j_date == NULL) {
        if (j_filename != NULL) (*env)->DeleteLocalRef(env, j_filename);
        if (j_date != NULL) (*env)->DeleteLocalRef(env, j_date);
        return NULL;
    }

    jobject obj = (*env)->NewObject(
        env,
        g_object_info_cls,
        g_object_info_ctor,
        object_handle,
        (jint)oi.storage_id,
        (jint)oi.obj_format,
        (jlong)(uint64_t)oi.compressed_size,
        j_filename,
        j_date,
        (jint)oi.img_width,
        (jint)oi.img_height,
        (jint)oi.thumb_compressed_size
    );

    (*env)->DeleteLocalRef(env, j_filename);
    (*env)->DeleteLocalRef(env, j_date);
    return obj;
}

JNIEXPORT jbyteArray JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeGetThumb(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jint object_handle
) {
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL || !ctx->session_open) {
        return NULL;
    }

    struct PtpRuntime *rt = ctx->rt;
    unsigned int offset = 0;
    unsigned int length = 0;

    ptp_mutex_lock(rt);
    int rc = fuji_get_thumb(rt, (int)object_handle, &offset, &length);
    if (rc != 0 || length == 0) {
        if (rc != 0) {
            record_ptp_failure(ctx, "GetThumb", PTP_OC_GetThumb, rc);
        } else {
            set_diag(ctx, "GetThumb returned empty length (handle=%d)", (int)object_handle);
        }
        ptp_mutex_unlock(rt);
        return NULL;
    }

    uint8_t *payload = ptp_get_payload(rt);
    unsigned int payload_len = ptp_get_payload_length(rt);
    if (payload == NULL || offset > payload_len || length > (payload_len - offset)) {
        ptp_mutex_unlock(rt);
        LOGE("Invalid thumb bounds: off=%u len=%u payload=%u", offset, length, payload_len);
        return NULL;
    }

    jbyteArray out = (*env)->NewByteArray(env, (jsize)length);
    if (out != NULL) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)length, (const jbyte *)(payload + offset));
    }
    ptp_mutex_unlock(rt);

    return out;
}

JNIEXPORT jint JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeGetPartialObject(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jint object_handle,
    jlong offset,
    jint max_bytes,
    jbyteArray out_buffer
) {
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL || !ctx->session_open || out_buffer == NULL) {
        return PTP_RUNTIME_ERR;
    }

    if (offset < 0 || offset > 0xFFFFFFFFLL || max_bytes <= 0) {
        return PTP_RUNTIME_ERR;
    }

    jsize out_cap = (*env)->GetArrayLength(env, out_buffer);
    if (out_cap <= 0) {
        return PTP_RUNTIME_ERR;
    }

    unsigned int req_len = (unsigned int)max_bytes;
    if (req_len > (unsigned int)out_cap) {
        req_len = (unsigned int)out_cap;
    }
    if (req_len > (unsigned int)FUJI_MAX_PARTIAL_OBJECT) {
        req_len = (unsigned int)FUJI_MAX_PARTIAL_OBJECT;
    }

    struct PtpRuntime *rt = ctx->rt;
    if (ctx->cancel_flag) {
        return PTP_CANCELLED;
    }
    if (rt->io_kill_switch) {
        return PTP_CLOSED;
    }

    ptp_mutex_lock(rt);
    int rc = ptp_get_partial_object(
        rt,
        (uint32_t)object_handle,
        (unsigned int)offset,
        req_len
    );
    if (rc != 0) {
        record_ptp_failure(ctx, "GetPartialObject", PTP_OC_GetPartialObject, rc);
        ptp_mutex_unlock(rt);
        return (jint)rc;
    }

    unsigned int got = ptp_get_payload_length(rt);
    if (got > req_len) {
        got = req_len;
    }

    uint8_t *payload = ptp_get_payload(rt);
    if (got > 0 && payload != NULL) {
        (*env)->SetByteArrayRegion(
            env,
            out_buffer,
            0,
            (jsize)got,
            (const jbyte *)payload
        );
    }
    ptp_mutex_unlock(rt);

    return (jint)got;
}

JNIEXPORT jboolean JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeCloseSession(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL) {
        return JNI_FALSE;
    }

    struct PtpRuntime *rt = ctx->rt;
    int close_rc = 0;

    ptp_mutex_lock(rt);
    if (ctx->session_open && !rt->io_kill_switch && !rt->operation_kill_switch) {
        close_rc = ptp_close_session(rt);
        if (close_rc != 0) {
            record_ptp_failure(ctx, "CloseSession", PTP_OC_CloseSession, close_rc);
        }
        if (ctx->transport == TRANSPORT_IP) {
            uint8_t goodbye_pkt[] = {0x08, 0x00, 0x00, 0x00, 0xff, 0xff, 0xff, 0xff};
            ptpip_cmd_write(rt, goodbye_pkt, sizeof(goodbye_pkt));
        }
    }
    rt->operation_kill_switch = 1;
    rt->io_kill_switch = 1;
    ctx->session_open = false;

    detach_active_transport(ctx);
    ptp_mutex_unlock(rt);

    return close_rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeCancelActiveTransfer(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jboolean cancelled
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx != NULL) {
        ctx->cancel_flag = (cancelled == JNI_TRUE) ? 1 : 0;
    }
}

JNIEXPORT void JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeNotifyTransportDetached(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL) {
        return;
    }
    ctx->cancel_flag = 1;
    if (ctx->rt != NULL) {
        ctx->rt->io_kill_switch = 1;
        ctx->rt->operation_kill_switch = 1;
    }
}

JNIEXPORT jstring JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeGetLastDiagnostic(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->last_diag[0] == '\0') {
        return NULL;
    }
    return (*env)->NewStringUTF(env, ctx->last_diag);
}

JNIEXPORT jstring JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeGetCameraName(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->camera_name[0] == '\0') {
        return NULL;
    }
    return (*env)->NewStringUTF(env, ctx->camera_name);
}

JNIEXPORT jboolean JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeSupportsCameraSideResize(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->transport == TRANSPORT_USB) {
        return JNI_FALSE;
    }
    return ctx->supports_camera_resize ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jintArray JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeGetAvailableCardSlots(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL || !ctx->session_open || ctx->transport != TRANSPORT_IP) {
        return (*env)->NewIntArray(env, 0);
    }

    fujipriv_t *fuji = fuji_get(ctx->rt);
    if (fuji == NULL) {
        return (*env)->NewIntArray(env, 0);
    }

    int c0 = fuji->cards[0].id;
    int c1 = fuji->cards[1].id;
    if (c0 > 0 && c1 > 0 && c0 != c1) {
        jint slots[2];
        if (c0 < c1) {
            slots[0] = c0;
            slots[1] = c1;
        } else {
            slots[0] = c1;
            slots[1] = c0;
        }
        jintArray arr = (*env)->NewIntArray(env, 2);
        if (arr != NULL) {
            (*env)->SetIntArrayRegion(env, arr, 0, 2, slots);
        }
        return arr;
    }

    return (*env)->NewIntArray(env, 0);
}

JNIEXPORT jint JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeGetActiveCardSlot(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL || !ctx->session_open || ctx->transport != TRANSPORT_IP) {
        return 0;
    }

    fujipriv_t *fuji = fuji_get(ctx->rt);
    if (fuji == NULL) {
        return 0;
    }
    return (jint)fuji->card_id;
}

JNIEXPORT jboolean JNICALL
Java_com_fujimanager_nativeptp_FujiNativeBridge_nativeSwitchCardSlot(
    JNIEnv *env,
    jobject thiz,
    jlong session_ptr,
    jint slot_id
) {
    (void)env;
    (void)thiz;

    FujiSessionContext *ctx = from_handle(session_ptr);
    if (ctx == NULL || ctx->rt == NULL || !ctx->session_open || ctx->transport != TRANSPORT_IP) {
        return JNI_FALSE;
    }

    struct PtpRuntime *rt = ctx->rt;
    fujipriv_t *fuji = fuji_get(rt);
    if (fuji == NULL) {
        return JNI_FALSE;
    }

    if (fuji->transport != FUJI_FEATURE_XAPP_WIRELESS_COMM) {
        return JNI_FALSE;
    }

    int rc = configure_xapp_card_for_slot(rt, (int)slot_id);
    if (rc != 0) {
        record_ptp_failure(ctx, "SwitchCardSlot", PTP_OC_SetDevicePropValue, rc);
        LOGE("configure_xapp_card_for_slot(%d) failed: rc=%d", (int)slot_id, rc);
        return JNI_FALSE;
    }

    /* Ripristina il flag resize corrente dopo il reset di CompressSmall_D226 */
    set_resize_mode_internal(ctx, ctx->resize_for_mobile ? JNI_TRUE : JNI_FALSE);

    struct FujiCard *c = fuji_get_card(rt);
    set_diag(
        ctx,
        "switchCardSlot(%d) ok (cardId=%d cardN=%u)",
        (int)slot_id,
        fuji->card_id,
        c != NULL ? c->n_available_objects : 0u
    );
    return JNI_TRUE;
}
