#include "bound_socket.h"

#include <android/log.h>
#include <android/multinetwork.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#define LOG_TAG "FujiSocket"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

int64_t fuji_monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000L);
}

int bind_socket_to_network(int fd, int64_t net_handle) {
    if (fd < 0) {
        return -1;
    }
    if (net_handle == 0) {
        return 0;
    }
    if (android_setsocknetwork((net_handle_t)net_handle, fd) != 0) {
        LOGE("android_setsocknetwork(handle=%lld, fd=%d) failed: errno=%d (%s)",
             (long long)net_handle, fd, errno, strerror(errno));
        return -1;
    }
    return 0;
}

int connect_bound_tcp_socket(
    const char *ip,
    int port,
    int64_t net_handle,
    int connect_timeout_ms,
    int io_timeout_ms
) {
    if (ip == NULL || port <= 0 || port > 65535) {
        LOGE("Invalid IP/port arguments");
        return -1;
    }

    if (connect_timeout_ms <= 0) {
        connect_timeout_ms = 4000;
    }
    if (io_timeout_ms <= 0) {
        io_timeout_ms = 6000;
    }

    int64_t start_ms = fuji_monotonic_ms();

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    if (inet_pton(AF_INET, ip, &addr.sin_addr) != 1) {
        LOGE("Invalid IPv4 address: %s", ip);
        return -1;
    }

    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        LOGE("socket() failed: errno=%d (%s)", errno, strerror(errno));
        return -1;
    }

    if (bind_socket_to_network(fd, net_handle) != 0) {
        close(fd);
        return -1;
    }

    int yes = 1;
    if (setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &yes, sizeof(yes)) != 0) {
        LOGD("setsockopt(TCP_NODELAY) warning: errno=%d", errno);
    }
    if (setsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, &yes, sizeof(yes)) != 0) {
        LOGD("setsockopt(SO_KEEPALIVE) warning: errno=%d", errno);
    }

    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) != 0) {
        LOGE("Failed to enable O_NONBLOCK: errno=%d (%s)", errno, strerror(errno));
        close(fd);
        return -1;
    }

    int rc = connect(fd, (struct sockaddr *)&addr, sizeof(addr));
    if (rc < 0) {
        if (errno != EINPROGRESS) {
            LOGE("connect(%s:%d) failed immediately after %lld ms: errno=%d (%s)",
                 ip, port, (long long)(fuji_monotonic_ms() - start_ms), errno, strerror(errno));
            close(fd);
            return -1;
        }

        int64_t deadline = start_ms + connect_timeout_ms;
        while (1) {
            int64_t remaining = deadline - fuji_monotonic_ms();
            if (remaining <= 0) {
                LOGE("connect(%s:%d) timed out after %lld ms (limit=%d ms)",
                     ip, port, (long long)(fuji_monotonic_ms() - start_ms), connect_timeout_ms);
                close(fd);
                return -1;
            }

            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;

            int poll_rc = poll(&pfd, 1, (int)remaining);
            if (poll_rc < 0) {
                if (errno == EINTR) {
                    continue;
                }
                LOGE("poll() failed during connect after %lld ms: errno=%d (%s)",
                     (long long)(fuji_monotonic_ms() - start_ms), errno, strerror(errno));
                close(fd);
                return -1;
            }
            if (poll_rc == 0) {
                LOGE("poll() timed out connecting to %s:%d after %lld ms",
                     ip, port, (long long)(fuji_monotonic_ms() - start_ms));
                close(fd);
                return -1;
            }

            int so_err = 0;
            socklen_t so_len = sizeof(so_err);
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &so_err, &so_len) != 0) {
                LOGE("getsockopt(SO_ERROR) failed after %lld ms: errno=%d (%s)",
                     (long long)(fuji_monotonic_ms() - start_ms), errno, strerror(errno));
                close(fd);
                return -1;
            }
            if (so_err != 0) {
                LOGE("connect(%s:%d) failed via SO_ERROR=%d (%s) after %lld ms",
                     ip, port, so_err, strerror(so_err), (long long)(fuji_monotonic_ms() - start_ms));
                close(fd);
                return -1;
            }
            break;
        }
    }

    if (fcntl(fd, F_SETFL, flags & ~O_NONBLOCK) != 0) {
        LOGE("Failed to restore blocking mode: errno=%d (%s)", errno, strerror(errno));
        close(fd);
        return -1;
    }

    struct timeval tv;
    tv.tv_sec = io_timeout_ms / 1000;
    tv.tv_usec = (io_timeout_ms % 1000) * 1000;
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) != 0) {
        LOGE("setsockopt(SO_RCVTIMEO) failed: errno=%d (%s)", errno, strerror(errno));
        close(fd);
        return -1;
    }
    if (setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv)) != 0) {
        LOGE("setsockopt(SO_SNDTIMEO) failed: errno=%d (%s)", errno, strerror(errno));
        close(fd);
        return -1;
    }

    LOGD("connect_bound_tcp_socket(%s:%d, net_handle=%lld) connected in %lld ms (fd=%d)",
         ip, port, (long long)net_handle, (long long)(fuji_monotonic_ms() - start_ms), fd);
    return fd;
}
