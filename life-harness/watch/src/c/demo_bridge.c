#include <pebble.h>
#include "demo_bridge.h"
#include "harness_wire.h"

// Narrow pilot profile. e7 only ever means the synthetic Product review m01@1.
static const char hello[] =
    "{\"role\":\"watch\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"demo-m01\"]}";
static const char voice_hello[] =
    "{\"role\":\"watch\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"voice-v1\"]}";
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

// A note's audio goes over Pebble's microphone channel only. A durable pending
// marker is written before finish. A restart can look it up once, never record.
enum { VOICE_KEY = 102, START_MS = 10000, CONFIRM_MS = 10000 };
typedef struct {
    uint32_t counter, pending_session, queried, ask;
} VoiceMarker;
static VoiceMarker marker;
static bool voice_profile, mic_owned, cancel_pending, armed_response;
static uint32_t clock_start, clock_ms, displayed_elapsed;

// This deadline spans the entire initial HELLO, arm and mic startup. Neither
// a fresh connection nor a late reply extends the original button hold.
enum { QUICK_MS = 4000 };
static AppTimer *quick_timer;
static uint32_t quick_started;
static bool checked_launch;

static uint32_t now_ms(void) {
    time_t seconds;
    uint16_t ms;
    time_ms(&seconds, &ms);
    return (uint32_t)seconds * 1000u + ms;
}

unsigned bridge_seconds_left(void) {
    // time_ms is wall time. Ignore regressions (including unsigned underflow)
    // and out-of-window samples. Only the one-shot AppTimer ends a countdown.
    uint32_t elapsed = now_ms() - clock_start;
    if (elapsed > displayed_elapsed && elapsed < clock_ms) displayed_elapsed = elapsed;
    return (unsigned)((clock_ms - displayed_elapsed + 999u) / 1000u);
}

static bool voice_pending(void) {
    return view->capture == CAP_ARMING || view->capture == CAP_STARTING ||
           view->capture == CAP_RECORDING || view->capture == CAP_CONFIRM;
}

static bool awaiting_receipt(void) {
    return view->capture == CAP_SAVING || view->capture == CAP_LOOKUP;
}

static void stop_mic(void) {
    if (!mic_owned) return;
    mic_owned = false;
    // No stopped callback follows a local stop.
    mic_stream_to_phone_stop();
}

static bool store_voice(VoiceMarker next) {
    if (persist_write_data(VOICE_KEY, &next, sizeof(next)) != (int)sizeof(next)) {
        view->capture = CAP_STORAGE;
        return false;
    }
    marker = next;
    return true;
}

static void format_request(uint32_t sid) {
    snprintf(request, sizeof(request), "v-%u-%u", (unsigned)sid, (unsigned)marker.counter);
}

static void voice_timeout(void);
static void voice_connected(void);
static void voice_sent(void);
static void voice_reply(void);

static void clear_quick(void) {
    if (quick_timer) app_timer_cancel(quick_timer);
    quick_timer = NULL;
    if (view->capture == CAP_LINKING) {
        view->capture = CAP_IDLE;
        ui_home(view);
    }
}

static bool quick_expired(void) {
    // The timer enforces the limit even if the wall clock changes.
    return quick_timer && now_ms() - quick_started >= QUICK_MS;
}

static void quick_timeout(void *context) {
    (void)context;
    quick_timer = NULL;
    if (view->capture == CAP_LINKING) {
        clear_quick();
        redraw();
    } else {
        bridge_discard();
    }
}

void bridge_quick_launch(void) {
    if (checked_launch) return;
    checked_launch = true;
    if (launch_reason() != APP_LAUNCH_QUICK_LAUNCH ||
        launch_get_quick_launch_action() != APP_QUICK_LAUNCH_ACTION_HOLD) return;
    ButtonId button = launch_button();
    if ((button != BUTTON_ID_UP && button != BUTTON_ID_DOWN) ||
        view->screen != NOW || view->capture != CAP_IDLE || view->progress != IDLE ||
        session || marker.pending_session || !connection_service_peek_pebble_app_connection()) return;
    quick_started = now_ms();
    quick_timer = app_timer_register(QUICK_MS, quick_timeout, NULL);
    if (!quick_timer) return;
    view->ask = button == BUTTON_ID_DOWN;
    view->screen = CAPTURE;
    view->capture = CAP_LINKING;
    redraw();
}

static void disconnect(void) {
    clear_quick();
    stop_mic();
    if (voice_pending()) view->capture = CAP_INTERRUPTED;
    if (awaiting_receipt()) view->capture = CAP_UNKNOWN;
    view->voice_link = voice_profile = cancel_pending = armed_response = false;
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
    if (view->voice_link) voice_timeout();
    else disconnect();
}

static bool start_timer(void) {
    stop_timer();
    timeout = app_timer_register(voice_profile ? START_MS : WAIT_MS, on_timeout, NULL);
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
        if (voice_profile) voice_connected();
        else {
            clear_quick();
            view->linked = true;
        }
        redraw();
    } else if (view->voice_link) {
        voice_sent();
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

// voice-v1 is independent of demo-m01. Each explicit hold creates a new id.
// A quick launch is visible as a cancellable connecting screen before HELLO.
static void send_voice(const char *operation) {
    if (operation) {
        snprintf(payload, sizeof(payload), "{\"requestId\":\"%s\",\"op\":\"%s\"}",
                 request, operation);
        send_message(LH_REQUEST, payload);
    } else {
        snprintf(payload, sizeof(payload), "{\"requestId\":\"%s\"}", request);
        send_message(LH_CANCEL, payload);
    }
}

static void voice_connected(void) {
    view->voice_link = true;
    if (view->capture == CAP_LINKING) {
        if (!quick_timer || quick_expired() || view->screen != CAPTURE) {
            clear_quick();
            return;
        }
        view->capture = CAP_IDLE;
        bridge_record(view->ask);
        if (view->capture != CAP_ARMING) clear_quick();
        return;
    }
    if (view->capture == CAP_STORAGE || !marker.pending_session || marker.queried) return;
    VoiceMarker next = marker;
    next.queried = 1;
    if (!store_voice(next)) return;
    format_request(marker.pending_session);
    view->capture = CAP_LOOKUP;
    send_voice("lookup");
}

void bridge_record(bool ask) {
    if (view->screen != CAPTURE || !view->voice_link || voice_pending() ||
        awaiting_receipt() || view->capture == CAP_STORAGE) return;
    if (in_flight || cancel_pending) {
        view->capture = CAP_BUSY;
        return;
    }
    if (!connection_service_peek_pebble_app_connection()) {
        view->capture = CAP_INTERRUPTED;
        disconnect();
        return;
    }
    if (marker.counter == UINT32_MAX) {
        view->capture = CAP_STORAGE;
        return;
    }
    if (!store_voice((VoiceMarker){ .counter = marker.counter + 1, .ask = ask })) return;
    format_request(session);
    armed_response = false;
    view->ask = ask;
    view->capture = CAP_ARMING;
    send_voice(ask ? "ask" : "note");
}

static void abort_voice(Capture reason) {
    clear_quick();
    stop_timer();
    stop_mic();
    armed_response = false;
    view->capture = reason;
    if (view->voice_link) {
        if (in_flight) {
            // Preserve the outstanding packet until its outbox callback.
            cancel_pending = true;
            if (!start_timer()) disconnect();
        } else {
            send_voice(NULL);
        }
    }
    redraw();
}

void bridge_discard(void) {
    if (view->capture == CAP_LINKING) {
        clear_quick();
        redraw();
        return;
    }
    if (voice_pending()) abort_voice(CAP_DISCARDED);
}

void bridge_finish(void) {
    if (view->capture != CAP_RECORDING && view->capture != CAP_CONFIRM) return;
    stop_timer();
    stop_mic();
    VoiceMarker next = marker;
    next.pending_session = session;
    if (!store_voice(next)) {
        abort_voice(CAP_STORAGE);
        return;
    }
    view->capture = CAP_SAVING;
    send_voice("finish");
}

static bool countdown(uint32_t duration) {
    stop_timer();
    clock_start = now_ms();
    clock_ms = duration;
    displayed_elapsed = 0;
    timeout = app_timer_register(duration, on_timeout, NULL);
    return timeout != NULL;
}

static void voice_timeout(void) {
    if (view->capture == CAP_RECORDING) {
        stop_mic();
        if (!countdown(CONFIRM_MS)) {
            abort_voice(CAP_INTERRUPTED);
            return;
        }
        view->capture = CAP_CONFIRM;
        redraw();
    } else if (view->capture == CAP_CONFIRM) {
        bridge_discard();
    } else if (voice_pending()) {
        abort_voice(CAP_INTERRUPTED);
    } else {
        disconnect();
    }
}

static void stream_started(void *context) {
    if ((uintptr_t)context != marker.counter || view->capture != CAP_STARTING || !mic_owned)
        return;
    if (quick_expired() || !connection_service_peek_pebble_app_connection() ||
        view->screen != CAPTURE || !countdown(view->ask ? 11500u : 19500u)) {
        abort_voice(CAP_INTERRUPTED);
        return;
    }
    clear_quick();
    view->capture = CAP_RECORDING;
    redraw();
}

static void stream_stopped(MicStreamStopReason reason, void *context) {
    if ((uintptr_t)context != marker.counter || !mic_owned) return;
    mic_owned = false;
    abort_voice(reason == MicStreamStopReasonPhone ? CAP_DENIED : CAP_INTERRUPTED);
}

static void maybe_start_mic(void) {
    if (!armed_response || in_flight || view->capture != CAP_ARMING) return;
    armed_response = false;
    if (quick_expired() || view->screen != CAPTURE || !connection_service_peek_pebble_app_connection() ||
        !start_timer()) {
        abort_voice(CAP_INTERRUPTED);
        return;
    }
    view->capture = CAP_STARTING;
    MicStreamStartResult result = mic_stream_to_phone_start(
        (MicStreamHandlers){ .started = stream_started, .stopped = stream_stopped },
        (void *)(uintptr_t)marker.counter);
    if (result != MicStreamStartOk) {
        abort_voice(result == MicStreamStartErrBusy ? CAP_BUSY : CAP_DENIED);
        return;
    }
    mic_owned = true;
    redraw();
}

static void voice_sent(void) {
    if (cancel_pending) {
        cancel_pending = false;
        send_voice(NULL);
    } else if (tx.type == LH_CANCEL) {
        stop_timer();
    } else {
        maybe_start_mic();
    }
}

static bool valid_job(void) {
    char handle[49];
    if (!lh_json_text(rx.json, "job", handle, sizeof(handle)) || !handle[0]) return false;
    for (const char *c = handle; *c; ++c) {
        if (!((*c >= '0' && *c <= '9') || (*c >= 'a' && *c <= 'z') ||
              (*c >= 'A' && *c <= 'Z') || *c == '-' || *c == '_')) return false;
    }
    return true;
}

static void voice_reply(void) {
    if (!lh_json_is(rx.json, "requestId", request)) return;
    if (rx.type == LH_STATUS && view->capture == CAP_ARMING &&
        lh_json_is(rx.json, "state", "armed")) {
        armed_response = true;
        maybe_start_mic();
        return;
    }
    if (rx.type == LH_ERROR && voice_pending()) {
        clear_quick();
        stop_timer();
        stop_mic();
        armed_response = false;
        view->capture = CAP_DENIED;
        return;
    }
    if (!awaiting_receipt()) return;
    uint32_t event;
    bool queued = rx.type == LH_RECEIPT && lh_json_is(rx.json, "state", "queued") &&
                  lh_json_u32(rx.json, "event", &event) && event == 1 && valid_job();
    if (!queued && rx.type != LH_ERROR) return;
    stop_timer();
    VoiceMarker next = marker;
    next.pending_session = next.queried = 0;
    if (store_voice(next)) view->capture = queued ? CAP_SAVED : CAP_UNKNOWN;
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
    if ((!view->linked && !view->voice_link && (session || in_flight)) ||
        !connection_service_peek_pebble_app_connection()) return;
    Tuple *data = dict_read_first(in);
    if (!data || data->key != LH_WIRE_KEY || data->type != TUPLE_BYTE_ARRAY ||
        dict_read_next(in)) return;
    if (lh_rx_push(&rx, data->value->data, data->length,
                   session ? LH_WIRE_DEFAULT : LH_WIRE_MIN, session, now_ms()) != LH_WIRE_COMPLETE)
        return;
    if (!session) {
        uint32_t limit = 0, last = 0;
        bool voice = lh_json_has_cap(rx.json, "voice-v1");
        if (rx.type != LH_HELLO || rx.seq != 1 || !lh_json_is(rx.json, "role", "phone") ||
            voice == lh_json_has_cap(rx.json, "demo-m01") ||
            !lh_json_u32(rx.json, "limit", &limit) || limit != LH_WIRE_DEFAULT ||
            !lh_json_u32(rx.json, "lastSeen", &last) || last != 0) {
            lh_rx_reset(&rx);
            return;
        }
        session = rx.session;
        voice_profile = voice;
        send_message(LH_HELLO, voice ? voice_hello : hello);
    } else {
        if (view->voice_link) voice_reply();
        else handle_reply();
        redraw();
    }
}

void bridge_open(LifeUi *ui, void (*refresh)(void)) {
    view = ui;
    checked_launch = false;
    redraw = refresh;
    in_flight = false;
    marker = (VoiceMarker){0};
    if (persist_exists(VOICE_KEY)) {
        if (persist_read_data(VOICE_KEY, &marker, sizeof(marker)) != (int)sizeof(marker) ||
            !marker.counter || marker.queried > 1 || marker.ask > 1 ||
            (!marker.pending_session && marker.queried)) {
            view->capture = CAP_STORAGE;
        } else if (marker.pending_session) {
            view->ask = marker.ask;
            view->capture = CAP_UNKNOWN;
        }
    }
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
    disconnect();
    connection_service_unsubscribe();
    app_message_deregister_callbacks();
}
