#include "usb_transport.h"

#include <android/log.h>
#include <errno.h>
#include <linux/usbdevice_fs.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>

#define LOG_TAG "FujiUsbTransport"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

typedef struct FujiUsbTransport {
    int fd;
    int bulk_in_ep;
    int bulk_out_ep;
    int int_in_ep;
    int endpoint_max_packet;
    int timeout_ms;
} FujiUsbTransport;

static int is_disconnect_errno(int err) {
    return err == ENODEV || err == ESHUTDOWN || err == ENXIO || err == EBADF;
}

static int run_bulk_ioctl(
    struct PtpRuntime *r,
    FujiUsbTransport *usb,
    int endpoint,
    void *data,
    unsigned int length
) {
    if (r == NULL || usb == NULL || usb->fd < 0 || endpoint == 0) {
        return PTP_IO_ERR;
    }

    unsigned int chunk_len = length;
    if (chunk_len > FUJI_USB_MAX_BULK_CHUNK) {
        chunk_len = FUJI_USB_MAX_BULK_CHUNK;
    }

    struct usbdevfs_bulktransfer bulk;
    memset(&bulk, 0, sizeof(bulk));
    bulk.ep = (unsigned int)endpoint;
    bulk.len = chunk_len;
    bulk.timeout = (unsigned int)(usb->timeout_ms > 0 ? usb->timeout_ms : 6000);
    bulk.data = data;

    int rc;
    do {
        if (r->io_kill_switch) {
            return PTP_CLOSED;
        }
        rc = ioctl(usb->fd, USBDEVFS_BULK, &bulk);
    } while (rc < 0 && errno == EINTR);

    if (rc < 0) {
        int err = errno;
        if (is_disconnect_errno(err)) {
            LOGE("USB bulk ioctl disconnect ep=0x%x errno=%d (%s)",
                 endpoint, err, strerror(err));
            r->io_kill_switch = 1;
            r->operation_kill_switch = 1;
            usb->fd = -1;
            return PTP_CLOSED;
        }
        if (err == ETIMEDOUT || err == EAGAIN) {
            LOGD("USB bulk ioctl timeout ep=0x%x len=%u", endpoint, chunk_len);
            return PTP_IO_ERR;
        }
        LOGE("USB bulk ioctl failed ep=0x%x len=%u errno=%d (%s)",
             endpoint, chunk_len, err, strerror(err));
        return PTP_IO_ERR;
    }

    return rc;
}

int usb_transport_attach(
    struct PtpRuntime *r,
    int usb_fd,
    int bulk_in_ep,
    int bulk_out_ep,
    int int_in_ep,
    int max_packet_size,
    int timeout_ms
) {
    if (r == NULL || usb_fd < 0 || bulk_in_ep == 0 || bulk_out_ep == 0) {
        return PTP_RUNTIME_ERR;
    }

    usb_transport_detach(r);

    FujiUsbTransport *usb = (FujiUsbTransport *)calloc(1, sizeof(FujiUsbTransport));
    if (usb == NULL) {
        return PTP_OUT_OF_MEM;
    }

    usb->fd = usb_fd;
    usb->bulk_in_ep = bulk_in_ep;
    usb->bulk_out_ep = bulk_out_ep;
    usb->int_in_ep = int_in_ep;
    usb->endpoint_max_packet = max_packet_size > 0 ? max_packet_size : 512;
    usb->timeout_ms = timeout_ms > 0 ? timeout_ms : 6000;

    r->comm_backend = usb;
    r->connection_type = PTP_USB;
    r->max_packet_size = FUJI_USB_MAX_BULK_CHUNK;
    r->io_kill_switch = 0;
    r->operation_kill_switch = 0;

    LOGD("Attached USB fd=%d in=0x%02x out=0x%02x int=0x%02x epMax=%d",
         usb->fd, usb->bulk_in_ep, usb->bulk_out_ep, usb->int_in_ep,
         usb->endpoint_max_packet);
    return PTP_OK;
}

void usb_transport_detach(struct PtpRuntime *r) {
    if (r == NULL || r->comm_backend == NULL) {
        return;
    }
    FujiUsbTransport *usb = (FujiUsbTransport *)r->comm_backend;
    /* Do NOT close(usb->fd): UsbDeviceConnection owns the fd via Android fdsan. */
    usb->fd = -1;
    free(usb);
    r->comm_backend = NULL;
}

/* ---------------------------------------------------------------------------
 * libpict cl_backend.h USB implementation
 * --------------------------------------------------------------------------- */

int ptp_comm_init(struct PtpRuntime *r) {
    (void)r;
    return 0;
}

void ptp_comm_deinit(struct PtpRuntime *r) {
    if (r == NULL) {
        return;
    }
    usb_transport_detach(r);
    if (r->comm_priv != NULL) {
        free(r->comm_priv);
        r->comm_priv = NULL;
    }
}

struct PtpDeviceList *ptpusb_device_list(struct PtpRuntime *r) {
    (void)r;
    return NULL;
}

void ptpusb_free_device_list(struct PtpDeviceList *e) {
    if (e != NULL) {
        free(e);
    }
}

void ptpusb_free_device_list_entry(void *ptr) {
    (void)ptr;
}

int ptp_device_open(struct PtpRuntime *r, struct PtpDeviceEntry *entry) {
    (void)r;
    (void)entry;
    return PTP_UNSUPPORTED;
}

int ptp_device_connect(struct PtpRuntime *r) {
    (void)r;
    return PTP_UNSUPPORTED;
}

int ptp_cmd_write(struct PtpRuntime *r, void *to, unsigned int length) {
    if (r == NULL || r->io_kill_switch) {
        return PTP_CLOSED;
    }
    FujiUsbTransport *usb = (FujiUsbTransport *)r->comm_backend;
    if (usb == NULL || usb->fd < 0) {
        return PTP_CLOSED;
    }
    return run_bulk_ioctl(r, usb, usb->bulk_out_ep, to, length);
}

int ptp_cmd_read(struct PtpRuntime *r, void *to, unsigned int length) {
    if (r == NULL || r->io_kill_switch) {
        return PTP_CLOSED;
    }
    FujiUsbTransport *usb = (FujiUsbTransport *)r->comm_backend;
    if (usb == NULL || usb->fd < 0) {
        return PTP_CLOSED;
    }
    int rc = run_bulk_ioctl(r, usb, usb->bulk_in_ep, to, length);
    if (rc > 0 && r->report_read_progress != NULL) {
        r->report_read_progress(r, (unsigned int)rc);
    }
    return rc;
}

int ptp_read_int(struct PtpRuntime *r, void *to, unsigned int length) {
    if (r == NULL || r->io_kill_switch) {
        return PTP_CLOSED;
    }
    FujiUsbTransport *usb = (FujiUsbTransport *)r->comm_backend;
    if (usb == NULL || usb->fd < 0 || usb->int_in_ep == 0) {
        return PTP_UNSUPPORTED;
    }
    return run_bulk_ioctl(r, usb, usb->int_in_ep, to, length);
}

int ptpusb_get_status(struct PtpRuntime *r) {
    if (r == NULL || r->io_kill_switch) {
        return -1;
    }
    FujiUsbTransport *usb = (FujiUsbTransport *)r->comm_backend;
    if (usb == NULL || usb->fd < 0) {
        return -1;
    }

    char status_buf[2] = {0, 0};
    struct usbdevfs_ctrltransfer ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.bRequestType = 0x80;
    ctrl.bRequest = 0x00;
    ctrl.wValue = 0;
    ctrl.wIndex = 0;
    ctrl.wLength = sizeof(status_buf);
    ctrl.timeout = (unsigned int)(usb->timeout_ms > 0 ? usb->timeout_ms : PTP_TIMEOUT);
    ctrl.data = status_buf;

    int rc;
    do {
        rc = ioctl(usb->fd, USBDEVFS_CONTROL, &ctrl);
    } while (rc < 0 && errno == EINTR);

    return rc < 0 ? -1 : 0;
}

int ptp_device_reset(struct PtpRuntime *r) {
    (void)r;
    return PTP_UNSUPPORTED;
}

int ptp_device_close(struct PtpRuntime *r) {
    usb_transport_detach(r);
    return 0;
}
