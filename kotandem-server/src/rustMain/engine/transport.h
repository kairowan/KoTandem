#pragma once
#include <stdint.h>
// Each reactor belongs to one thread until joined. Only kt_notify may run
// concurrently. The waker remains valid until the owner frees the reactor.
void *kt_listen(const char *host, int port);
void *kt_split(void *reactor);
int kt_port(void *reactor);
void *kt_waker(void *reactor);
void kt_notify(void *waker);
int kt_poll(void *reactor, int millis, int *events, int count);
int kt_accept(void *reactor);
int kt_endpoint(void *reactor, int id, int remote, int8_t *address, int capacity);
int kt_transfer(void *reactor, int id, int8_t *bytes, int size, int writing);
void kt_disconnect(void *reactor, int id);
void kt_release(void *reactor);
// Same read result as kt_transfer. Only on a positive read, out contains
// offset/length pairs for procedure, Authorization and optional key,
// then body offset and total frame length (zero means pass all bytes to Ktor).
int kt_read_rpc(void *reactor, int id, int8_t *data, int capacity, int out[8]);
// The last status_len + request_len + trace_len bytes contain these ASCII fields in order.
// Returns the prefix length written without overlapping those fields, or -1 on error.
int kt_headers(int8_t *out, int capacity, int status_len, int request_len,
               int trace_len, int replay, int vary, int length);
int kt_pg_watch(void *reactor, int fd, int token);
int kt_pg_unwatch(void *reactor, int fd);
