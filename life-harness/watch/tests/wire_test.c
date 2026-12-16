#include "harness_wire.h"
#include "harness_json.h"

#include <assert.h>
#include <stdio.h>
#include <string.h>

typedef struct {
    const uint8_t *bytes;
    size_t len;
} TestFrame;

typedef struct {
    uint8_t type;
    uint32_t session, seq;
    uint16_t limit;
    const char *json;
    const TestFrame *frames;
    uint16_t count;
} TestVector;

#include "wire_vectors.h"

#define COUNT(arr) (sizeof(arr) / sizeof((arr)[0]))

/* Compare every encoded byte, then reassemble the original fixture bytes
 * out of order, with a duplicate before and after completion. */
static void golden(void) {
    LhRx rx = {0};
    uint8_t buf[LH_WIRE_MAX + 1];
    for (size_t i = 0; i < COUNT(vectors); ++i) {
        LhTx tx;
        const TestVector *v = &vectors[i];
        const uint32_t sid = v->type == LH_HELLO ? 0 : v->session;
        assert(lh_tx_init(&tx, v->type, v->session, v->seq, v->json,
                          strlen(v->json), v->limit));
        assert(tx.count == v->count);
        assert(!lh_tx_frame(&tx, v->count, buf, sizeof(buf)));
        for (uint16_t n = v->count; n != 0;) {
            --n;
            const TestFrame f = v->frames[n];
            assert(!lh_tx_frame(&tx, n, buf, f.len - 1));
            assert(lh_tx_frame(&tx, n, buf + 1, f.len) == f.len);
            assert(!memcmp(buf + 1, f.bytes, f.len));
            assert(lh_rx_push(&rx, f.bytes, f.len, v->limit, sid, 0) ==
                   (n == 0 ? LH_WIRE_COMPLETE : LH_WIRE_MORE));
            assert(lh_rx_push(&rx, buf + 1, f.len, v->limit, sid, 1) == LH_WIRE_DUPLICATE);
        }
        assert(rx.type == v->type && rx.seq == v->seq && rx.session == v->session);
        assert(rx.len == strlen(v->json) && !strcmp(rx.json, v->json));
        assert(!lh_rx_expire(&rx, UINT32_MAX));
    }
}

static void limits(void) {
    uint8_t buf[LH_WIRE_MAX];
    LhTx tx;
    char body[LH_PAYLOAD_MAX + 1];
    /* Fill the entire payload with valid fields, each at most 96 UTF-8 bytes. */
    memcpy(body, "{\"items\":[", 10);
    size_t pos = 10;
    for (unsigned i = 0; i < 20; ++i) {
        body[pos++] = '"';
        memset(body + pos, 'a', 96);
        pos += 96;
        body[pos++] = '"';
        body[pos++] = ',';
    }
    body[pos++] = '"';
    memset(body + pos, 'b', LH_PAYLOAD_MAX - 3 - pos);
    memcpy(body + LH_PAYLOAD_MAX - 3, "\"]}", 4);
    assert(!lh_tx_init(&tx, LH_REQUEST, 1, 1, body, sizeof(body), 96));
    assert(!lh_tx_init(&tx, LH_REQUEST, 1, 1, "{}", 2, 31));
    assert(!lh_tx_init(&tx, LH_REQUEST, 1, 1, "{}", 2, 241));
    assert(!lh_tx_init(&tx, LH_HELLO, 1, 1, "{}", 2, 96));
    assert(!lh_tx_init(&tx, LH_REQUEST, 0, 1, "{}", 2, 96));
    assert(!lh_tx_init(&tx, LH_REQUEST, 1, 0, "{}", 2, 96));
    assert(!lh_tx_init(&tx, LH_REQUEST, 1, 1, "[]", 2, 96));
    assert(!lh_tx_frame(&tx, 0, buf, sizeof(buf)));

    for (uint16_t limit = LH_WIRE_MIN; limit <= LH_WIRE_MAX; ++limit) {
        LhRx rx = {0};
        assert(lh_tx_init(&tx, LH_REQUEST, UINT32_MAX, UINT32_MAX, body, strlen(body), limit));
        if (limit == LH_WIRE_MIN) assert(tx.count == LH_PARTS_MAX);
        for (uint16_t n = 0; n < tx.count; ++n) {
            const size_t size = lh_tx_frame(&tx, n, buf, sizeof(buf));
            assert(size > LH_WIRE_HEADER && size <= limit);
            assert(lh_rx_push(&rx, buf, size, limit, tx.session, n) ==
                   (n + 1 == tx.count ? LH_WIRE_COMPLETE : LH_WIRE_MORE));
        }
        assert(rx.len == LH_PAYLOAD_MAX && !strcmp(rx.json, body));
        assert(lh_tx_init(&tx, LH_REQUEST, UINT32_MAX, 1, "{}", 2, limit));
        const size_t len = lh_tx_frame(&tx, 0, buf, sizeof(buf));
        assert(lh_rx_push(&rx, buf, len, limit, tx.session, 0) == LH_WIRE_STALE);
    }
}

static void malformed(void) {
    LhRx rx = {0};
    uint8_t buf[LH_WIRE_MAX];
    const TestFrame ok = parts_2[0];
    const uint8_t broken[][2] = {
        {1, 0}, {1, 9}, {2, 0}, {6, 0}, {10, 1}, {11, 255}, {12, 0},
        {12, 2}, {13, 255}, {14, 0}, {14, 57}, {15, 8}, {15, 255}
    };
    for (size_t i = 0; i < COUNT(broken); ++i) {
        memcpy(buf, ok.bytes, ok.len);
        buf[broken[i][0]] = broken[i][1];
        assert(lh_rx_push(&rx, buf, ok.len, 96, 81, 0) == LH_WIRE_INVALID);
    }
    for (size_t i = 0; i < ok.len; ++i)
        assert(lh_rx_push(&rx, ok.bytes, i, 96, 81, 0) == LH_WIRE_INVALID);
    assert(lh_rx_push(&rx, ok.bytes, ok.len, 96, 0, 0) == LH_WIRE_STALE);
    assert(lh_rx_push(&rx, ok.bytes, ok.len, 96, 82, 0) == LH_WIRE_STALE);
    assert(lh_rx_push(&rx, ok.bytes, ok.len, 32, 81, 0) == LH_WIRE_INVALID);
    assert(lh_rx_push(&rx, ok.bytes, ok.len, 241, 81, 0) == LH_WIRE_INVALID);
    assert(lh_rx_push(&rx, parts_1[0].bytes, 32, 96, 0, 0) == LH_WIRE_INVALID);
    memcpy(buf, ok.bytes, ok.len);
    buf[0] = 2;
    assert(lh_rx_push(&rx, buf, ok.len, 96, 81, 0) == LH_WIRE_VERSION);
    buf[0] = 1;
    buf[ok.len - 1] ^= 1u;
    assert(lh_rx_push(&rx, buf, ok.len, 96, 81, 0) == LH_WIRE_CRC);

    /* Independently valid CRC32 for [] still fails the JSON object requirement. */
    const uint8_t array[] = {1,2,81,0,0,0,2,0,0,0,0,0,1,0,2,0,0x29,0xbb,0x4c,0x0d,'[',']'};
    assert(lh_rx_push(&rx, array, sizeof(array), 96, 81, 0) == LH_WIRE_JSON);
    assert(lh_rx_push(&rx, ok.bytes, ok.len, 96, 81, 0) == LH_WIRE_COMPLETE);
}

static LhWireResult push(LhRx *rx, TestFrame f, uint32_t ms) {
    return lh_rx_push(rx, f.bytes, f.len, 96, 81, ms);
}

static void interrupted(void) {
    LhRx rx = {0};
    const TestFrame first = parts_5[0], second = parts_5[1];
    const uint32_t t = UINT32_MAX - 4000u;
    assert(push(&rx, parts_4[0], t) == LH_WIRE_COMPLETE);
    assert(push(&rx, first, t) == LH_WIRE_MORE);
    assert(push(&rx, first, t + 10000u) == LH_WIRE_DUPLICATE);
    assert(push(&rx, parts_6[0], t + 10000u) == LH_WIRE_BUSY);
    assert(!lh_rx_expire(&rx, t + LH_WIRE_IDLE_MS - 1));
    assert(lh_rx_expire(&rx, t + LH_WIRE_IDLE_MS));
    assert(!rx.received && !rx.json[0]);
    assert(push(&rx, parts_4[0], 12000) == LH_WIRE_STALE);

    uint8_t data[LH_WIRE_MAX];
    const size_t altered[] = {1, 16, 20};
    for (size_t i = 0; i < COUNT(altered); ++i) {
        assert(push(&rx, first, 13000) == LH_WIRE_MORE);
        memcpy(data, first.bytes, first.len);
        data[altered[i]] ^= 1u;
        assert(lh_rx_push(&rx, data, first.len, 96, 81, 13001) == LH_WIRE_CONFLICT);
        assert(!rx.received && !rx.json[0]);
    }
    assert(push(&rx, second, 14000) == LH_WIRE_MORE);
    assert(push(&rx, first, 14001) == LH_WIRE_COMPLETE);
    assert(push(&rx, parts_4[0], 14002) == LH_WIRE_STALE);
    lh_rx_reset(&rx);
    assert(push(&rx, parts_4[0], 14003) == LH_WIRE_COMPLETE);
}

static void field_limit(const char *name, size_t bytes, uint8_t type) {
    char body[300];
    const int prefix = snprintf(body, sizeof(body), "{\"%s\":\"", name);
    assert(prefix > 0 && (size_t)prefix + bytes + 8 <= sizeof(body));
    char *field = body + prefix;
    memset(field, 'a', bytes);
    /* Escape is six wire bytes, two decoded UTF-8 bytes. */
    memcpy(field + bytes - 2, "\\u00E9\"}", 9);
    assert(lh_json_valid(body, strlen(body), type));
    memcpy(field + bytes - 2, "a\\u00E9\"}", 10);
    assert(!lh_json_valid(body, strlen(body), type));
}

static void json_fields(void) {
    field_limit("label", 64, LH_STATUS);
    field_limit("name", 96, LH_TOOL);
    field_limit("command", 256, LH_REQUEST);
    field_limit("command", 96, LH_HELLO);
    const char *bad[] = {
        "", "[]", "{}{}", "{\"a\":1,}", "{\"a\":01}", "{\"a\":0e}",
        "{\"a\":[1,]}", "{\"a\":-}", "{\"a\":{\"x\":1,\"x\":1}}",
        "{\"a\":\"\\uD800\"}", "{\"a\":\"\\uD811\\u0042\"}", "{\"a\":\"\\udfff\"}",
        "{\"a\":\"\\u0000\"}", "{\"a\":\"\x80\"}", "{\"a\":\"\xc0\x80\"}",
        "{\"a\":\"\xed\xa0\x80\"}", "{\"a\":\"\xf4\x90\x80\x80\"}",
        "{\"a\":\"\xe0\x80\x80\"}", "{\"a\":\"\\z\"}", "{\"\\u0061\":1}",
        "{\"a\":[[[[[[[[[[[[]]]]]]]]]]]]}"
    };
    for (size_t i = 0; i < COUNT(bad); ++i) assert(!lh_json_valid(bad[i], strlen(bad[i]), LH_REQUEST));
    uint32_t n;
    assert(lh_json_u32("{\"a\":4294967295}", "a", &n) && n == UINT32_MAX);
    assert(!lh_json_u32("{\"a\":4294967296}", "a", &n));
    assert(!lh_json_u32("{\"a\":-1}", "a", &n));
    assert(!lh_json_u32("{\"a\":1.0}", "a", &n));
    assert(!lh_json_u32("{\"a\":1e2}", "a", &n));
    assert(!lh_json_u32("{\"a\":2,\"a\":1}", "a", &n));
    assert(!lh_json_u32("{\"obj\":{\"a\":1}}", "a", &n));
    const char *value = " {\"a\":\"é\\u20AC\\uD834\\uDD1E\", \"b\":[{},null,true,false,-0.1e2]} ";
    assert(lh_json_is(value, "a", "é€\xf0\x9d\x84\x9e"));
    char out[10];
    assert(lh_json_text(value, "a", out, sizeof(out)));
    assert(!lh_json_text(value, "a", out, sizeof(out) - 1) && !out[0]);
    assert(lh_json_has_cap(vectors[0].json, "cards"));
    assert(!lh_json_has_cap(vectors[0].json, "card"));
    assert(lh_json_has_cap("{\"caps\":[\"demo-m01\"]}", "demo-m01"));
    assert(!lh_json_has_cap("{\"caps\":[\"demo-m01\",2]}", "demo-m01"));
    assert(!lh_json_has_cap("{\"caps\":[],\"caps\":[\"x\"]}", "x"));
}

int main(void) {
    golden();
    limits();
    malformed();
    interrupted();
    json_fields();
    puts("PASS watch transport: 8 golden vectors, all 209 frame limits, malformed input, retries, JSON");
    return 0;
}
