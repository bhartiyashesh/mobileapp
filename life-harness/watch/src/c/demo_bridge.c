#include <pebble.h>
#include "demo_bridge.h"
#include "harness_wire.h"

// Narrow pilot profile. e7 only ever means the synthetic Product review m01@1.
static const char hello[] =
    "{\"role\":\"watch\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"demo-m01\"]}";
static LifeUi *view;
static void (*redraw)(void);
static LhRx rx;
static LhTx tx;
static uint16_t part;
static uint32_t session, sequence, event_no;
static bool in_flight;
static AppTimer *timeout;
static char request[24], payload[96], job[32];

// A single write reserves the ID and marks it pending before any bytes leave.
// Low two bits are the number of unconfirmed attempts, high bits the counter.
enum { STORAGE_KEY = 101, MAX_ID = 0x1fffffff, WAIT_MS = 20000 };
static int32_t saved;
static int attempts(void) { return saved & 3; }

static bool save(int32_t next) {
    if (persist_write_int(STORAGE_KEY, next) != (int)sizeof(next)) {
        view->progress = STORAGE_ERROR;
        return false;
    }
    saved = next;
    return true;
}

static void stop_timer(void) {
    if (timeout) app_timer_cancel(timeout);
    timeout = NULL;
}

static void disconnect(void) {
    stop_timer();
    if (view->progress == WAITING) view->progress = attempts() == 1 ? RETRY : UNKNOWN;
    if (view->progress == QUEUED) view->progress = REVIEW;
    view->armed = view->linked = false;
    session = sequence = event_no = 0;
    job[0] = '\0';
    lh_rx_reset(&rx);
    // If the OS still owes us an outbox callback, let it drain before rebinding.
    redraw();
}

static void on_connection(bool connected) {
    if (!connected) disconnect();
}

static void on_timeout(void *context) {
    (void)context;
    timeout = NULL;
    disconnect();
}

static bool start_timer(void) {
    stop_timer();
    timeout = app_timer_register(WAIT_MS, on_timeout, NULL);
    return timeout != NULL;
}

static void send_frame(void) {
    uint8_t frame[LH_WIRE_DEFAULT];
    size_t n = lh_tx_frame(&tx, part, frame, sizeof(frame));
    DictionaryIterator *out = NULL;
    if (!n || app_message_outbox_begin(&out) != APP_MSG_OK || !out ||
        dict_write_data(out, LH_WIRE_KEY, frame, n) != DICT_OK ||
        app_message_outbox_send() != APP_MSG_OK) {
        disconnect();
        return;
    }
    in_flight = true;
}

static void send_message(uint8_t type, const char *json) {
    if (!session || in_flight || sequence == UINT32_MAX ||
        !lh_tx_init(&tx, type, session, ++sequence, json, strlen(json),
                    type == LH_HELLO ? LH_WIRE_MIN : LH_WIRE_DEFAULT) ||
        !start_timer()) {
        disconnect();
        return;
    }
    part = 0;
    send_frame();
}

static void on_sent(DictionaryIterator *sent, void *context) {
    (void)sent;
    (void)context;
    in_flight = false;
    if (!session || tx.session != session) return;
    if (++part < tx.count) {
        send_frame();
    } else if (tx.type == LH_HELLO) {
        stop_timer();
        view->linked = true;
        redraw();
    }
    // A transport ACK never advances the business state.
}

static void on_failed(DictionaryIterator *sent, AppMessageResult reason, void *context) {
    (void)sent;
    (void)reason;
    (void)context;
    in_flight = false;
    disconnect();
}

void bridge_submit(void) {
    if (!view->linked || in_flight ||
        (view->progress != IDLE && view->progress != READY &&
         view->progress != RETRY && view->progress != REVIEW &&
         view->progress != REJECTED)) return;
    int id = saved >> 2;
    if (!attempts()) id++;
    if (id > MAX_ID || attempts() >= 2) {
        view->progress = UNKNOWN;
        return;
    }
    if (!save((id << 2) | (attempts() + 1))) return;
    snprintf(request, sizeof(request), "watch-A-%d", id);
    snprintf(payload, sizeof(payload),
             "{\"requestId\":\"%s\",\"op\":\"slides\",\"source\":\"e7\"}", request);
    job[0] = '\0';
    event_no = 0;
    view->progress = WAITING;
    send_message(LH_REQUEST, payload);
}

static void handle_reply(void) {
    uint32_t event = 0;
    if (view->progress == WAITING && lh_json_is(rx.json, "requestId", request)) {
        if (rx.type == LH_ERROR && lh_json_is(rx.json, "code", "INPUT_REQUIRED")) {
            if (save(saved & ~3)) view->progress = REJECTED;
            disconnect();
        } else if (rx.type == LH_RECEIPT && lh_json_is(rx.json, "state", "queued") &&
                   lh_json_u32(rx.json, "event", &event) && event == 1 &&
                   lh_json_text(rx.json, "job", job, sizeof(job)) && job[0]) {
            event_no = event;
            if (save(saved & ~3)) {
                view->progress = QUEUED;
                if (!start_timer()) disconnect();
            } else disconnect();
        }
    } else if (view->progress == QUEUED && rx.type == LH_STATUS &&
               lh_json_is(rx.json, "job", job) &&
               lh_json_u32(rx.json, "event", &event) && event > event_no) {
        stop_timer();
        // Do not render labels from an untrusted peer. A gap requires review.
        view->progress = event == event_no + 1 && lh_json_is(rx.json, "state", "ready")
                             ? READY : REVIEW;
        event_no = event;
        disconnect();  // Exactly one demo request per negotiated session.
    }
}

static void on_received(DictionaryIterator *in, void *context) {
    (void)context;
    if ((!view->linked && (session || in_flight)) ||
        !connection_service_peek_pebble_app_connection()) return;
    Tuple *data = dict_read_first(in);
    if (!data || data->key != LH_WIRE_KEY || data->type != TUPLE_BYTE_ARRAY ||
        dict_read_next(in)) return;
    time_t seconds;
    uint16_t ms;
    time_ms(&seconds, &ms);
    uint32_t now = (uint32_t)seconds * 1000u + ms;
    if (lh_rx_push(&rx, data->value->data, data->length,
                   session ? LH_WIRE_DEFAULT : LH_WIRE_MIN, session, now) != LH_WIRE_COMPLETE)
        return;
    if (!session) {
        uint32_t limit = 0, last = 0;
        if (rx.type != LH_HELLO || rx.seq != 1 || !lh_json_is(rx.json, "role", "phone") ||
            !lh_json_has_cap(rx.json, "demo-m01") ||
            !lh_json_u32(rx.json, "limit", &limit) || limit != LH_WIRE_DEFAULT ||
            !lh_json_u32(rx.json, "lastSeen", &last) || last != 0) {
            lh_rx_reset(&rx);
            return;
        }
        session = rx.session;
        send_message(LH_HELLO, hello);
    } else {
        handle_reply();
        redraw();
    }
}

void bridge_open(LifeUi *ui, void (*refresh)(void)) {
    view = ui;
    redraw = refresh;
    saved = persist_exists(STORAGE_KEY) ? persist_read_int(STORAGE_KEY) : 0;
    if (saved < 0 || attempts() == 3 || (attempts() && !(saved >> 2)))
        view->progress = STORAGE_ERROR;
    else if (attempts()) view->progress = attempts() == 1 ? RETRY : UNKNOWN;
    app_message_register_inbox_received(on_received);
    app_message_register_outbox_sent(on_sent);
    app_message_register_outbox_failed(on_failed);
    connection_service_subscribe((ConnectionHandlers){.pebble_app_connection_handler = on_connection});
    if (app_message_open(128, 128) != APP_MSG_OK) app_message_deregister_callbacks();
}

void bridge_close(void) {
    stop_timer();
    connection_service_unsubscribe();
    app_message_deregister_callbacks();
}
