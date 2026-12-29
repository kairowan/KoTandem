#pragma once
#include <stdint.h>

// The dispatcher owns state for the entire call. A non-null reply is consumed exactly
// once by kt_reply or kt_profile on that same thread. Input and output bytes are
// borrowed synchronously. len=-1 closes the pool. len=-2 cancels a still outstanding
// request without transferring another reference or expecting a second completion.
typedef void (*KtRequest)(void *state, void *reply, const int8_t *input, int len);
typedef void (*KtTask)(void *task, int status);
int kt_bind(const int8_t *token, int len);
int kt_run(int index, int typed, void *state, KtRequest request, KtTask resume);
void kt_post(int index, void *task);
void kt_readable(int fd, void *task, KtTask resume);
void kt_reply(void *reply, int status, const int8_t *body, int len);
void kt_profile(void *reply, const int8_t *id, int id_len, const int8_t *name, int name_len,
                const int8_t *avatar, int avatar_len);
