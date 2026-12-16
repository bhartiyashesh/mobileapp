#include "harness_wire.h"
#include "harness_json.h"

#include <string.h>

#define LH_VERSION 1u

/* The on-wire format is little-endian. Frames can be unaligned. */
static uint16_t get16(const uint8_t *p) {
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

static uint32_t get32(const uint8_t *p) {
    return (uint32_t)get16(p) | ((uint32_t)get16(p + 2) << 16);
}

static void put16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)v;
    p[1] = (uint8_t)(v >> 8);
}

static void put32(uint8_t *p, uint32_t v) {
    put16(p, (uint16_t)v);
    put16(p + 2, (uint16_t)(v >> 16));
}

/* IEEE CRC-32 over the complete UTF-8 bytes. This is not authentication. */
static uint32_t checksum(const char *p, size_t n) {
    uint32_t crc = UINT32_MAX;
    while (n-- != 0) {
        crc ^= (uint8_t)*p++;
        for (unsigned bit = 0; bit < 8; ++bit) {
            crc = (crc >> 1) ^ ((crc & 1u) ? UINT32_C(0xedb88320) : 0u);
        }
    }
    return ~crc;
}

static bool valid_profile(uint8_t type, uint16_t limit) {
    return type >= LH_HELLO && type <= LH_ERROR &&
           limit >= LH_WIRE_MIN && limit <= LH_WIRE_MAX &&
           (type != LH_HELLO || limit == LH_WIRE_MIN);
}

static uint16_t part_count(size_t len, size_t stride) {
    return (uint16_t)(1 + (len - 1) / stride);
}

bool lh_tx_init(LhTx *tx, uint8_t type, uint32_t session, uint32_t seq,
                const char *json, size_t len, uint16_t limit) {
    if (!tx) return false;
    memset(tx, 0, sizeof(*tx));
    if (!valid_profile(type, limit) || !session || !seq || !json ||
        !len || len > LH_PAYLOAD_MAX || !lh_json_valid(json, len, type)) {
        return false;
    }
    tx->json = json;
    tx->session = session;
    tx->seq = seq;
    tx->crc = checksum(json, len);
    tx->type = type;
    tx->len = (uint16_t)len;
    tx->limit = limit;
    tx->count = part_count(len, (size_t)limit - LH_WIRE_HEADER);
    return true;
}

size_t lh_tx_frame(const LhTx *tx, uint16_t part, uint8_t *out, size_t capacity) {
    if (!tx || !out || !tx->json || !valid_profile(tx->type, tx->limit) ||
        !tx->session || !tx->seq || !tx->len || tx->len > LH_PAYLOAD_MAX ||
        part >= tx->count) return 0;

    const size_t stride = (size_t)tx->limit - LH_WIRE_HEADER;
    if (tx->count != part_count(tx->len, stride)) return 0;
    const size_t offset = part * stride;
    const size_t remaining = tx->len - offset;
    const size_t chunk = remaining < stride ? remaining : stride;
    if (capacity < LH_WIRE_HEADER + chunk) return 0;

    out[0] = LH_VERSION;
    out[1] = tx->type;
    put32(out + 2, tx->session);
    put32(out + 6, tx->seq);
    put16(out + 10, part);
    put16(out + 12, tx->count);
    put16(out + 14, tx->len);
    put32(out + 16, tx->crc);
    memcpy(out + LH_WIRE_HEADER, tx->json + offset, chunk);
    return LH_WIRE_HEADER + chunk;
}

void lh_rx_reset(LhRx *rx) {
    if (rx) memset(rx, 0, sizeof(*rx));
}

static void discard_partial(LhRx *rx) {
    const uint32_t last = rx->last_completed;
    const uint32_t session = rx->session;
    lh_rx_reset(rx);
    rx->last_completed = last;
    if (last) rx->session = session;
}

static bool assembling(const LhRx *rx) {
    return rx->received < rx->count;
}

bool lh_rx_expire(LhRx *rx, uint32_t now_ms) {
    if (!rx || !assembling(rx) ||
        (uint32_t)(now_ms - rx->last_ms) < LH_WIRE_IDLE_MS) return false;
    discard_partial(rx);
    return true;
}

LhWireResult lh_rx_push(LhRx *rx, const uint8_t *frame, size_t len,
                        uint16_t limit, uint32_t session, uint32_t now_ms) {
    if (!rx || !frame || len <= LH_WIRE_HEADER || len > limit ||
        limit > LH_WIRE_MAX) return LH_WIRE_INVALID;
    lh_rx_expire(rx, now_ms);
    if (frame[0] != LH_VERSION) return LH_WIRE_VERSION;
    const uint8_t type = frame[1];
    const uint32_t sid = get32(frame + 2);
    const uint32_t seq = get32(frame + 6);
    const uint16_t part = get16(frame + 10);
    const uint16_t count = get16(frame + 12);
    const uint16_t total = get16(frame + 14);
    const uint32_t crc = get32(frame + 16);
    if (!valid_profile(type, limit) || !sid || !seq || !total ||
        total > LH_PAYLOAD_MAX || part >= count) return LH_WIRE_INVALID;

    const size_t stride = (size_t)limit - LH_WIRE_HEADER;
    if (count != part_count(total, stride)) return LH_WIRE_INVALID;
    const size_t offset = part * stride;
    const size_t remaining = total - offset;
    const size_t chunk = remaining < stride ? remaining : stride;
    if (len != LH_WIRE_HEADER + chunk) return LH_WIRE_INVALID;

    if ((!session && type != LH_HELLO) || (session && sid != session) ||
        (rx->session && sid != rx->session) || seq < rx->last_completed ||
        (seq == rx->last_completed && seq != rx->seq)) return LH_WIRE_STALE;

    if (seq != rx->seq) {
        if (assembling(rx)) return LH_WIRE_BUSY;
        rx->session = sid;
        rx->seq = seq;
        rx->type = type;
        rx->limit = limit;
        rx->count = count;
        rx->received = 0;
        rx->len = total;
        rx->crc = crc;
        memset(rx->seen, 0, sizeof(rx->seen));
    } else if (type != rx->type || limit != rx->limit || count != rx->count ||
               total != rx->len || crc != rx->crc) {
        if (assembling(rx)) discard_partial(rx);
        return LH_WIRE_CONFLICT;
    }

    const uint8_t *bytes = frame + LH_WIRE_HEADER;
    uint8_t *seen = &rx->seen[part / 8u];
    const uint8_t mask = (uint8_t)(1u << (part % 8u));
    if (*seen & mask) {
        if (!memcmp(rx->json + offset, bytes, chunk)) return LH_WIRE_DUPLICATE;
        if (assembling(rx)) discard_partial(rx);
        return LH_WIRE_CONFLICT;
    }

    memcpy(rx->json + offset, bytes, chunk);
    *seen |= mask;
    rx->last_ms = now_ms;
    rx->received++;
    if (rx->received < rx->count) return LH_WIRE_MORE;
    rx->json[total] = '\0';
    if (checksum(rx->json, total) != crc) {
        discard_partial(rx);
        return LH_WIRE_CRC;
    }
    if (!lh_json_valid(rx->json, total, type)) {
        discard_partial(rx);
        return LH_WIRE_JSON;
    }
    rx->last_completed = seq;
    return LH_WIRE_COMPLETE;
}
