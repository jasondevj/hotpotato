/*
 * Minimal native HTTP/1.1 load client used as a "speed of light" reference for hotpotato's benchmarks.
 *
 * Closed loop: every connection keeps `depth` requests in flight (depth > 1 = pipelining) and writes one new request
 * per response received, batched into a single write per read. Pre-encoded request bytes, no allocation on the hot
 * path, no timeouts and no error recovery: this measures what the kernel's socket API costs, not what a usable client
 * costs.
 *
 * Two parse modes:
 *   raw   finds the end of the headers and the Content-Length by substring search, and ignores everything else.
 *   full  parses every response with picohttpparser (status line and all headers, validated), then frames the body
 *         the way a real HTTP/1.1 client must: Content-Length, or chunked transfer-encoding.
 *
 * Build: cc -O3 -march=native -pthread -o hpbench hpbench.c third_party/picohttpparser/picohttpparser.c
 * Usage: hpbench <label> <scenario> <host> <port> <connections> <depth> <threads> <warmup-s> <measure-s> [raw|full]
 * Prints one "RESULT {json}" line in the same format as ClientBenchmark.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include "third_party/picohttpparser/picohttpparser.h"

#ifdef __linux__
#include <sys/epoll.h>
#else
#include <sys/event.h>
#endif

#define READ_BUFFER (256 * 1024)
#define MAX_DEPTH 1024
#define HISTOGRAM_BUCKETS 200000
#define MAX_HEADERS 64

static const char REQUEST[] = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n";
#define REQUEST_LENGTH (sizeof(REQUEST) - 1)

typedef struct {
    int fd;
    char *in;
    size_t start, end;
    long body_remaining; /* -1: waiting for headers */
    int chunked;
    struct phr_chunked_decoder decoder;
    uint64_t sent_at[MAX_DEPTH]; /* ring of send timestamps, FIFO like the responses */
    unsigned head, tail;
} connection;

typedef struct {
    int id, connection_count, depth;
    connection *connections;
    uint64_t completed, failures;
    uint64_t *histogram;
    pthread_t thread;
} worker;

static const char *host;
static int port;
static char *batch; /* MAX_DEPTH pre-encoded requests back to back */
static atomic_int phase; /* 0 warmup, 1 measuring, 2 stop */
static int full_parse;

static uint64_t now_nanos(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t) ts.tv_sec * 1000000000ull + (uint64_t) ts.tv_nsec;
}

static void die(const char *what) {
    perror(what);
    exit(1);
}

static void send_requests(worker *w, connection *c, int count) {
    uint64_t t = now_nanos();
    for (int i = 0; i < count; i++) {
        c->sent_at[c->tail++ % MAX_DEPTH] = t;
    }
    size_t length = REQUEST_LENGTH * (size_t) count, written = 0;
    while (written < length) {
        ssize_t n = write(c->fd, batch + written, length - written);
        if (n > 0) {
            written += (size_t) n;
        } else if (n < 0 && (errno == EAGAIN || errno == EINTR)) {
            continue; /* tiny writes on a fresh socket buffer: spinning is fine for a benchmark */
        } else {
            die("write");
        }
    }
    (void) w;
}

static long content_length(const char *headers, size_t length) {
    static const char name[] = "\ncontent-length:";
    size_t n = sizeof(name) - 1;
    for (size_t i = 0; i + n <= length; i++) {
        if (strncasecmp(headers + i, name, n) == 0) {
            return strtol(headers + i + n, NULL, 10);
        }
    }
    return 0;
}

static void response_done(worker *w, connection *c, uint64_t received_at) {
    uint64_t sent = c->sent_at[c->head++ % MAX_DEPTH];
    if (atomic_load_explicit(&phase, memory_order_relaxed) == 1) {
        uint64_t micros = (received_at - sent) / 1000;
        w->histogram[micros < HISTOGRAM_BUCKETS ? micros : HISTOGRAM_BUCKETS]++;
        w->completed++;
    }
}

static void compact(connection *c) {
    if (c->start == c->end) {
        c->start = c->end = 0;
    } else if (READ_BUFFER - c->end < 64 * 1024) {
        memmove(c->in, c->in + c->start, c->end - c->start);
        c->end -= c->start;
        c->start = 0;
    }
}

static int header_is(const struct phr_header *h, const char *lower_name) {
    size_t n = strlen(lower_name);
    return h->name_len == n && strncasecmp(h->name, lower_name, n) == 0;
}

static int value_has_token(const struct phr_header *h, const char *token) {
    size_t n = strlen(token);
    for (size_t i = 0; i + n <= h->value_len; i++) {
        if (strncasecmp(h->value + i, token, n) == 0) {
            return 1;
        }
    }
    return 0;
}

static long parse_length(const struct phr_header *h) {
    long value = 0;
    for (size_t i = 0; i < h->value_len; i++) {
        char ch = h->value[i];
        if (ch < '0' || ch > '9') {
            return -1;
        }
        value = value * 10 + (ch - '0');
    }
    return value;
}

/* Full parse: every response goes through picohttpparser and is framed like a real HTTP/1.1 client would. */
static int parse_responses_full(worker *w, connection *c, uint64_t received_at) {
    int done = 0;
    for (;;) {
        if (c->body_remaining < 0 && !c->chunked) {
            int minor_version, status;
            const char *msg;
            size_t msg_len, num_headers = MAX_HEADERS;
            struct phr_header headers[MAX_HEADERS];
            int parsed = phr_parse_response(c->in + c->start, c->end - c->start, &minor_version, &status, &msg,
                                            &msg_len, headers, &num_headers, 0);
            if (parsed == -2) {
                break;
            }
            if (parsed < 0) {
                fprintf(stderr, "malformed response\n");
                exit(1);
            }
            if (status != 200) {
                w->failures++;
            }

            long length = -1;
            int chunked = 0, close = minor_version == 0;
            for (size_t i = 0; i < num_headers; i++) {
                if (header_is(&headers[i], "content-length")) {
                    length = parse_length(&headers[i]);
                } else if (header_is(&headers[i], "transfer-encoding")) {
                    chunked = value_has_token(&headers[i], "chunked");
                } else if (header_is(&headers[i], "connection")) {
                    close = value_has_token(&headers[i], "close") ||
                            (close && !value_has_token(&headers[i], "keep-alive"));
                }
            }
            if (close || (!chunked && length < 0)) {
                /* A close-delimited body would end the connection; this benchmark keeps connections open. */
                w->failures++;
            }
            c->start += (size_t) parsed;
            if (chunked) {
                memset(&c->decoder, 0, sizeof(c->decoder));
                c->decoder.consume_trailer = 1;
                c->chunked = 1;
            } else {
                c->body_remaining = length < 0 ? 0 : length;
            }
        }

        if (c->chunked) {
            /* Decodes in place; the decoded body is discarded, so only the undecoded tail is kept. */
            size_t length = c->end - c->start;
            ssize_t left = phr_decode_chunked(&c->decoder, c->in + c->start, &length);
            if (left == -1) {
                fprintf(stderr, "malformed chunked body\n");
                exit(1);
            }
            if (left == -2) {
                c->end = c->start;
                break;
            }
            c->start += length;
            c->end = c->start + (size_t) left;
            c->chunked = 0;
            response_done(w, c, received_at);
            done++;
            continue;
        }

        size_t available = c->end - c->start;
        if ((size_t) c->body_remaining > available) {
            c->body_remaining -= (long) available;
            c->start = c->end;
            break;
        }
        c->start += (size_t) c->body_remaining;
        c->body_remaining = -1;
        response_done(w, c, received_at);
        done++;
    }
    compact(c);
    return done;
}

/* Parses as many complete responses as are buffered; returns how many completed. */
static int parse_responses(worker *w, connection *c, uint64_t received_at) {
    if (full_parse) {
        return parse_responses_full(w, c, received_at);
    }
    int done = 0;
    for (;;) {
        if (c->body_remaining < 0) {
            char *buffered = c->in + c->start;
            size_t available = c->end - c->start;
            char *header_end = memmem(buffered, available, "\r\n\r\n", 4);
            if (header_end == NULL) {
                break;
            }
            size_t header_length = (size_t) (header_end - buffered) + 4;
            if (available < 12 || memcmp(buffered + 9, "200", 3) != 0) {
                w->failures++;
            }
            c->body_remaining = content_length(buffered, header_length);
            c->start += header_length;
        }

        size_t available = c->end - c->start;
        if ((size_t) c->body_remaining > available) {
            c->body_remaining -= (long) available;
            c->start = c->end;
            break;
        }
        c->start += (size_t) c->body_remaining;
        c->body_remaining = -1;
        response_done(w, c, received_at);
        done++;
    }
    compact(c);
    return done;
}

static int connect_to_server(void) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) {
        die("socket");
    }
    struct sockaddr_in address = {0};
    address.sin_family = AF_INET;
    address.sin_port = htons((uint16_t) port);
    if (inet_pton(AF_INET, host, &address.sin_addr) != 1) {
        fprintf(stderr, "host must be an IPv4 address\n");
        exit(1);
    }
    if (connect(fd, (struct sockaddr *) &address, sizeof(address)) != 0) {
        die("connect");
    }
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    return fd;
}

static void on_readable(worker *w, connection *c) {
    for (;;) {
        size_t space = READ_BUFFER - c->end;
        ssize_t n = read(c->fd, c->in + c->end, space);
        if (n > 0) {
            c->end += (size_t) n;
            int completed = parse_responses(w, c, now_nanos());
            if (completed > 0 && atomic_load_explicit(&phase, memory_order_relaxed) != 2) {
                send_requests(w, c, completed);
            }
            if ((size_t) n < space) {
                return; /* short read: socket drained; the level-triggered poller reports it again */
            }
        } else if (n < 0 && (errno == EAGAIN || errno == EINTR)) {
            return;
        } else {
            die("read");
        }
    }
}

static void *run_worker(void *argument) {
    worker *w = argument;
#ifdef __linux__
    int poller = epoll_create1(0);
#else
    int poller = kqueue();
#endif
    if (poller < 0) {
        die("poller");
    }

    for (int i = 0; i < w->connection_count; i++) {
        connection *c = &w->connections[i];
        c->fd = connect_to_server();
        c->in = malloc(READ_BUFFER);
        c->body_remaining = -1;
#ifdef __linux__
        struct epoll_event event = {.events = EPOLLIN, .data.ptr = c};
        if (epoll_ctl(poller, EPOLL_CTL_ADD, c->fd, &event) != 0) {
            die("epoll_ctl");
        }
#else
        struct kevent change;
        EV_SET(&change, c->fd, EVFILT_READ, EV_ADD, 0, 0, c);
        if (kevent(poller, &change, 1, NULL, 0, NULL) != 0) {
            die("kevent");
        }
#endif
        send_requests(w, c, w->depth);
    }

    while (atomic_load_explicit(&phase, memory_order_relaxed) != 2) {
#ifdef __linux__
        struct epoll_event events[64];
        int ready = epoll_wait(poller, events, 64, 100);
        for (int i = 0; i < ready; i++) {
            on_readable(w, events[i].data.ptr);
        }
#else
        struct kevent events[64];
        struct timespec timeout = {0, 100000000};
        int ready = kevent(poller, NULL, 0, events, 64, &timeout);
        for (int i = 0; i < ready; i++) {
            on_readable(w, events[i].udata);
        }
#endif
    }
    return NULL;
}

static double cpu_seconds(void) {
    struct rusage usage;
    getrusage(RUSAGE_SELF, &usage);
    return (double) usage.ru_utime.tv_sec + usage.ru_utime.tv_usec / 1e6 +
           (double) usage.ru_stime.tv_sec + usage.ru_stime.tv_usec / 1e6;
}

static double percentile(const uint64_t *histogram, uint64_t total, double p) {
    uint64_t target = (uint64_t) ((double) total * p + 0.999999), seen = 0;
    for (int i = 0; i <= HISTOGRAM_BUCKETS; i++) {
        seen += histogram[i];
        if (seen >= target) {
            return i;
        }
    }
    return HISTOGRAM_BUCKETS;
}

int main(int argc, char **argv) {
    if (argc != 10 && argc != 11) {
        fprintf(stderr, "usage: %s <label> <scenario> <host> <port> <connections> <depth> <threads> "
                        "<warmup-s> <measure-s> [raw|full]\n", argv[0]);
        return 2;
    }
    full_parse = argc == 11 && strcmp(argv[10], "full") == 0;
    const char *label = argv[1], *scenario = argv[2];
    host = argv[3];
    port = atoi(argv[4]);
    int connections = atoi(argv[5]), depth = atoi(argv[6]), threads = atoi(argv[7]);
    int warmup = atoi(argv[8]), measure = atoi(argv[9]);
    if (depth < 1 || depth > MAX_DEPTH || threads < 1 || connections < threads) {
        fprintf(stderr, "need 1 <= depth <= %d and 1 <= threads <= connections\n", MAX_DEPTH);
        return 2;
    }

    batch = malloc(REQUEST_LENGTH * MAX_DEPTH);
    for (int i = 0; i < MAX_DEPTH; i++) {
        memcpy(batch + i * REQUEST_LENGTH, REQUEST, REQUEST_LENGTH);
    }

    worker *workers = calloc((size_t) threads, sizeof(worker));
    for (int t = 0; t < threads; t++) {
        worker *w = &workers[t];
        w->id = t;
        w->depth = depth;
        w->connection_count = connections / threads + (t < connections % threads ? 1 : 0);
        w->connections = calloc((size_t) w->connection_count, sizeof(connection));
        w->histogram = calloc(HISTOGRAM_BUCKETS + 1, sizeof(uint64_t));
        pthread_create(&w->thread, NULL, run_worker, w);
    }

    sleep((unsigned) warmup);
    double cpu_start = cpu_seconds();
    uint64_t start = now_nanos();
    atomic_store(&phase, 1);
    sleep((unsigned) measure);
    atomic_store(&phase, 2);
    uint64_t elapsed = now_nanos() - start;
    double cpu = cpu_seconds() - cpu_start;
    for (int t = 0; t < threads; t++) {
        pthread_join(workers[t].thread, NULL);
    }

    uint64_t *histogram = calloc(HISTOGRAM_BUCKETS + 1, sizeof(uint64_t));
    uint64_t requests = 0, failures = 0;
    for (int t = 0; t < threads; t++) {
        requests += workers[t].completed;
        failures += workers[t].failures;
        for (int i = 0; i <= HISTOGRAM_BUCKETS; i++) {
            histogram[i] += workers[t].histogram[i];
        }
    }
    double seconds = (double) elapsed / 1e9;
    printf("RESULT {\"label\":\"%s\",\"scenario\":\"%s\",\"requests\":%llu,\"failures\":%llu,"
           "\"seconds\":%.3f,\"throughput\":%.1f,\"cpuUsPerReq\":%.3f,\"allocBytesPerReq\":0.0,"
           "\"gcCount\":0,\"gcMs\":0,\"p50us\":%.1f,\"p90us\":%.1f,\"p99us\":%.1f,\"p999us\":%.1f,"
           "\"maxUs\":0.0,\"firstFailure\":\"\"}\n",
           label, scenario, (unsigned long long) requests, (unsigned long long) failures, seconds,
           requests / seconds, requests ? cpu * 1e6 / (double) requests : 0.0,
           percentile(histogram, requests, 0.50), percentile(histogram, requests, 0.90),
           percentile(histogram, requests, 0.99), percentile(histogram, requests, 0.999));
    return 0;
}
