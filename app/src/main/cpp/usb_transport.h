#ifndef FUJIMANAGER_USB_TRANSPORT_H
#define FUJIMANAGER_USB_TRANSPORT_H

#include <libpict.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Linux kernel usbfs per-URB limit (MAX_USBFS_BUFFER_SIZE) */
#define FUJI_USB_MAX_BULK_CHUNK 16384

/**
 * Attach an opened Android UsbDeviceConnection fileDescriptor and endpoint
 * addresses to a PtpRuntime session via r->comm_backend (never r->comm_priv).
 *
 * Ownership of usb_fd remains with Android UsbDeviceConnection (fdsan); C code
 * MUST NOT close(usb_fd).
 */
int usb_transport_attach(
    struct PtpRuntime *r,
    int usb_fd,
    int bulk_in_ep,
    int bulk_out_ep,
    int int_in_ep,
    int max_packet_size,
    int timeout_ms
);

/**
 * Detach and free the Android USB transport state from r->comm_backend.
 * Does NOT close usb_fd (owned by Java/Kotlin UsbDeviceConnection).
 */
void usb_transport_detach(struct PtpRuntime *r);

#ifdef __cplusplus
}
#endif

#endif /* FUJIMANAGER_USB_TRANSPORT_H */
