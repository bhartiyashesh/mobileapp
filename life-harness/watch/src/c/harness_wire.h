#ifndef LIFE_HARNESS_WIRE_H
#define LIFE_HARNESS_WIRE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* Limits apply to dictionary key 1's byte array, not the full AppMessage. */
enum {
    LH_WIRE_KEY = 1,
    LH_WIRE_HEADER = 20,
    LH_WIRE_MIN = 32,
    LH_WIRE_DEFAULT = 96,
    LH_WIRE_MAX = 240,
    LH_WIRE_IDLE_MS = 15000,
    LH_PAYLOAD_MAX = 2048,
    LH_PARTS_MAX = 1 + (LH_PAYLOAD_MAX - 1) / (LH_WIRE_MIN - LH_WIRE_HEADER)
};

typedef enum {
    LH_HELLO = 1, LH_REQUEST, LH_RECEIPT, LH_STATUS,
    LH_CARD, LH_TOOL, LH_CANCEL, LH_ERROR
} LhWireType;

typedef enum {
    LH_WIRE_MORE = 0,
    LH_WIRE_COMPLETE = 1,
    LH_WIRE_DUPLICATE = 2,
    LH_WIRE_INVALID = -1,
    LH_WIRE_VERSION = -2,
    LH_WIRE_STALE = -3,
    LH_WIRE_BUSY = -4,
    LH_WIRE_CONFLICT = -5,
    LH_WIRE_CRC = -6,
    LH_WIRE_JSON = -7
} LhWireResult;

/* The source JSON must remain unchanged until the last part is sent. */
typedef struct {
    const char *json;
    uint32_t session, seq, crc;
    uint16_t len, limit, count;
    uint8_t type;
} LhTx;

bool lh_tx_init(LhTx *tx, uint8_t type, uint32_t session, uint32_t seq,
                const char *json, size_t len, uint16_t limit);
/* Returns bytes written for zero-based part, or 0 on invalid arguments. */
size_t lh_tx_frame(const LhTx *tx, uint16_t part, uint8_t *out, size_t capacity);

/* Keep in static storage, zero-initialized. One assembly per connection.
 * Read type/session/seq/len/json ONLY on LH_WIRE_COMPLETE, before next push.
 * No bytes of a partial or duplicate message authorize an action.
 */
typedef struct {
    uint32_t session, seq, last_completed, crc, last_ms;
    uint16_t len, limit, count, received;
    uint8_t type;
    uint8_t seen[(LH_PARTS_MAX + 7) / 8];
    char json[LH_PAYLOAD_MAX + 1];
} LhRx;

/* Reset on disconnect and before binding a new session. While session is
 * zero only a 32-byte profile HELLO is accepted. Pass monotonic milliseconds.
 * Once bound, use that session ID and the negotiated limit. */
void lh_rx_reset(LhRx *rx);
bool lh_rx_expire(LhRx *rx, uint32_t now_ms);
LhWireResult lh_rx_push(LhRx *rx, const uint8_t *frame, size_t len,
                        uint16_t limit, uint32_t session, uint32_t now_ms);

/* Read a single field from a NUL-terminated object. UTF-8 strings are decoded
 * to the caller's buffer without truncation. Unknown or mistyped fields fail.
 * The application still owns message-specific schema and permission checks. */
bool lh_json_u32(const char *json, const char *key, uint32_t *out);
bool lh_json_text(const char *json, const char *key, char *out, size_t capacity);
bool lh_json_is(const char *json, const char *key, const char *value);
bool lh_json_has_cap(const char *json, const char *value);

#endif
