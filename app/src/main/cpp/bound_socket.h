#ifndef FUJIMANAGER_BOUND_SOCKET_H
#define FUJIMANAGER_BOUND_SOCKET_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Return monotonic clock timestamp in milliseconds.
 */
int64_t fuji_monotonic_ms(void);

/**
 * Bind an existing socket descriptor to an Android Network handle.
 * If net_handle == 0, binding is skipped and 0 is returned.
 */
int bind_socket_to_network(int fd, int64_t net_handle);

/**
 * Create a TCP socket, bind it to net_handle before connect(), perform a
 * non-blocking connect() guarded by poll() + SO_ERROR, then restore blocking
 * mode with SO_RCVTIMEO and SO_SNDTIMEO configured.
 *
 * Returns a connected socket fd (>= 0) on success, or -1 on error.
 */
int connect_bound_tcp_socket(
    const char *ip,
    int port,
    int64_t net_handle,
    int connect_timeout_ms,
    int io_timeout_ms
);

#ifdef __cplusplus
}
#endif

#endif /* FUJIMANAGER_BOUND_SOCKET_H */
