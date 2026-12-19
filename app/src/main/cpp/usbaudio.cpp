// Reads an isochronous USB audio IN endpoint through usbfs.
// Android's Java USB API cannot do isochronous transfers, so this talks to
// the file descriptor of an opened UsbDeviceConnection directly.
#include <jni.h>
#include <android/log.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <poll.h>
#include <errno.h>
#include <pthread.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>
#include <atomic>
#include <vector>
#include <algorithm>

#define LOG_TAG "usbaudio"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

const size_t kFifoSize = 4u * 1024u * 1024u;

struct Stream {
    int fd = -1;
    int pktSize = 0;
    std::atomic<bool> running{false};
    std::atomic<int> failedErrno{0};
    std::vector<usbdevfs_urb*> urbs;
    pthread_t thread;
    pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
    pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
    uint8_t* fifo = nullptr;
    size_t head = 0;
    size_t tail = 0;
    size_t count = 0;
    long packets = 0;
    long errors = 0;
    long overruns = 0;
    long long bytes = 0;
    long hist[1024];
};

Stream* g = nullptr;
pthread_mutex_t gMu = PTHREAD_MUTEX_INITIALIZER;

void fifoPush(Stream* s, const uint8_t* data, size_t len) {
    if (s->count + len > kFifoSize) {
        s->overruns++;
        return;
    }
    size_t first = std::min(len, kFifoSize - s->head);
    memcpy(s->fifo + s->head, data, first);
    if (len > first) memcpy(s->fifo, data + first, len - first);
    s->head = (s->head + len) % kFifoSize;
    s->count += len;
}

size_t fifoPop(Stream* s, uint8_t* out, size_t maxLen) {
    size_t n = std::min(maxLen, s->count);
    size_t first = std::min(n, kFifoSize - s->tail);
    memcpy(out, s->fifo + s->tail, first);
    if (n > first) memcpy(out + first, s->fifo, n - first);
    s->tail = (s->tail + n) % kFifoSize;
    s->count -= n;
    return n;
}

bool submit(Stream* s, usbdevfs_urb* u, int pkts) {
    for (int i = 0; i < pkts; i++) {
        u->iso_frame_desc[i].length = (unsigned int)s->pktSize;
        u->iso_frame_desc[i].actual_length = 0;
        u->iso_frame_desc[i].status = 0;
    }
    u->status = 0;
    u->actual_length = 0;
    u->error_count = 0;
    u->start_frame = 0;
    return ioctl(s->fd, USBDEVFS_SUBMITURB, u) == 0;
}

void* reapLoop(void* arg) {
    Stream* s = static_cast<Stream*>(arg);
    while (s->running) {
        struct pollfd pfd;
        pfd.fd = s->fd;
        pfd.events = POLLOUT;
        pfd.revents = 0;
        int pr = poll(&pfd, 1, 100);
        if (pr < 0) {
            if (errno == EINTR) continue;
            s->failedErrno = errno;
            break;
        }
        if (pr == 0) continue;
        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
            s->failedErrno = ENODEV;
            break;
        }
        while (s->running) {
            usbdevfs_urb* urb = nullptr;
            if (ioctl(s->fd, USBDEVFS_REAPURBNDELAY, &urb) < 0) {
                if (errno != EAGAIN && errno != EINTR) s->failedErrno = errno;
                break;
            }
            if (urb == nullptr) break;
            int pkts = urb->number_of_packets;
            pthread_mutex_lock(&s->mu);
            for (int i = 0; i < pkts; i++) {
                s->packets++;
                const usbdevfs_iso_packet_desc& d = urb->iso_frame_desc[i];
                if (d.status != 0) {
                    s->errors++;
                    continue;
                }
                unsigned int len = d.actual_length;
                if (len < 1024) s->hist[len]++;
                if (len > 0) {
                    const uint8_t* src = static_cast<const uint8_t*>(urb->buffer) + (size_t)i * s->pktSize;
                    fifoPush(s, src, len);
                    s->bytes += len;
                }
            }
            pthread_cond_signal(&s->cv);
            pthread_mutex_unlock(&s->mu);
            if (s->running && !submit(s, urb, pkts)) {
                s->failedErrno = errno ? errno : EIO;
            }
        }
        if (s->failedErrno != 0) break;
    }
    pthread_mutex_lock(&s->mu);
    pthread_cond_broadcast(&s->cv);
    pthread_mutex_unlock(&s->mu);
    return nullptr;
}

void destroyStream(Stream* s) {
    for (usbdevfs_urb* u : s->urbs) ioctl(s->fd, USBDEVFS_DISCARDURB, u);
    // Reap what the kernel hands back so it never writes into freed memory.
    for (int i = 0; i < 50; i++) {
        usbdevfs_urb* urb = nullptr;
        if (ioctl(s->fd, USBDEVFS_REAPURBNDELAY, &urb) < 0) {
            if (errno == EAGAIN) {
                usleep(2000);
                continue;
            }
            break;
        }
    }
    for (usbdevfs_urb* u : s->urbs) {
        free(u->buffer);
        free(u);
    }
    s->urbs.clear();
    free(s->fifo);
    s->fifo = nullptr;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_example_multirec_UsbNative_start(JNIEnv*, jclass, jint fd, jint ep, jint pktSize,
                                          jint pktsPerUrb, jint nUrbs) {
    pthread_mutex_lock(&gMu);
    bool busy = (g != nullptr);
    pthread_mutex_unlock(&gMu);
    if (busy) return -1000;

    Stream* s = new Stream();
    s->fd = fd;
    s->pktSize = pktSize;
    memset(s->hist, 0, sizeof(s->hist));
    s->fifo = static_cast<uint8_t*>(malloc(kFifoSize));

    for (int u = 0; u < nUrbs; u++) {
        size_t sz = sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * (size_t)pktsPerUrb;
        usbdevfs_urb* urb = static_cast<usbdevfs_urb*>(calloc(1, sz));
        urb->type = USBDEVFS_URB_TYPE_ISO;
        urb->endpoint = static_cast<unsigned char>(ep);
        urb->flags = USBDEVFS_URB_ISO_ASAP;
        urb->buffer = malloc((size_t)pktsPerUrb * (size_t)pktSize);
        urb->buffer_length = pktsPerUrb * pktSize;
        urb->number_of_packets = pktsPerUrb;
        s->urbs.push_back(urb);
        if (!submit(s, urb, pktsPerUrb)) {
            int e = errno;
            LOGE("submit failed: %d", e);
            destroyStream(s);
            delete s;
            return e ? -e : -1;
        }
    }

    s->running = true;
    pthread_mutex_lock(&gMu);
    g = s;
    pthread_mutex_unlock(&gMu);
    pthread_create(&s->thread, nullptr, reapLoop, s);
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_multirec_UsbNative_read(JNIEnv* env, jclass, jbyteArray arr, jint offset,
                                         jint timeoutMs) {
    pthread_mutex_lock(&gMu);
    Stream* s = g;
    pthread_mutex_unlock(&gMu);
    if (s == nullptr) return -1;

    static uint8_t tmp[65536];
    int room = env->GetArrayLength(arr) - offset;
    if (room <= 0) return 0;

    pthread_mutex_lock(&s->mu);
    if (s->count == 0 && s->running && s->failedErrno == 0) {
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_sec += timeoutMs / 1000;
        ts.tv_nsec += (long)(timeoutMs % 1000) * 1000000L;
        if (ts.tv_nsec >= 1000000000L) {
            ts.tv_sec += 1;
            ts.tv_nsec -= 1000000000L;
        }
        pthread_cond_timedwait(&s->cv, &s->mu, &ts);
    }
    size_t want = std::min((size_t)room, sizeof(tmp));
    size_t n = fifoPop(s, tmp, want);
    pthread_mutex_unlock(&s->mu);

    if (n == 0) return s->failedErrno != 0 ? -1 : 0;
    env->SetByteArrayRegion(arr, offset, (jsize)n, reinterpret_cast<const jbyte*>(tmp));
    return (jint)n;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_multirec_UsbNative_stop(JNIEnv*, jclass) {
    pthread_mutex_lock(&gMu);
    Stream* s = g;
    g = nullptr;
    pthread_mutex_unlock(&gMu);
    if (s == nullptr) return;
    s->running = false;
    pthread_join(s->thread, nullptr);
    destroyStream(s);
    delete s;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_multirec_UsbNative_stats(JNIEnv* env, jclass) {
    char out[512];
    out[0] = '\0';
    pthread_mutex_lock(&gMu);
    Stream* s = g;
    if (s != nullptr) {
        pthread_mutex_lock(&s->mu);
        char lens[160];
        lens[0] = '\0';
        bool used[1024];
        memset(used, 0, sizeof(used));
        for (int k = 0; k < 4; k++) {
            int best = -1;
            long bestCount = 0;
            for (int i = 0; i < 1024; i++) {
                if (!used[i] && s->hist[i] > bestCount) {
                    bestCount = s->hist[i];
                    best = i;
                }
            }
            if (best < 0) break;
            used[best] = true;
            char piece[40];
            snprintf(piece, sizeof(piece), " %dB x%ld", best, bestCount);
            strncat(lens, piece, sizeof(lens) - strlen(lens) - 1);
        }
        snprintf(out, sizeof(out), "pkts=%ld err=%ld bytes=%lld overrun=%ld errno=%d\nlens:%s",
                 s->packets, s->errors, s->bytes, s->overruns, s->failedErrno.load(), lens);
        pthread_mutex_unlock(&s->mu);
    }
    pthread_mutex_unlock(&gMu);
    return env->NewStringUTF(out);
}
