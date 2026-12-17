#include "pebble.h"
#include "demo_bridge.h"
#include "harness_wire.h"
#include <assert.h>

static AppMessageCallback inbox, sent;
static FailedCallback failed;
static ConnectionHandlers connection;
static DictionaryIterator out;
static Value bytes;
static Tuple frame = {.value = &bytes};
static AppTimer timer, quick;
static AppLaunchReason reason;
static AppQuickLaunchAction action;
static ButtonId button;
static bool connected = true;

AppLaunchReason launch_reason(void) { return reason; }
AppQuickLaunchAction launch_get_quick_launch_action(void) {
    assert(reason == APP_LAUNCH_QUICK_LAUNCH);
    return action;
}
ButtonId launch_button(void) {
    assert(reason == APP_LAUNCH_QUICK_LAUNCH && action == APP_QUICK_LAUNCH_ACTION_HOLD);
    return button;
}
static int32_t store;
static bool write_fails, pending;
static LifeUi ui;
static uint32_t timer_ms;
static uint32_t voice_marker[4];
static MicStreamStartResult mic_result;
static MicStreamHandlers handlers;
static void *mic_context;
static bool mic_active, fail_timer;
static int mic_starts, mic_stops;

MicStreamStartResult mic_stream_to_phone_start(MicStreamHandlers h, void *context) {
    assert(!mic_active);
    mic_starts++;
    if (mic_result == MicStreamStartOk) {
        handlers = h;
        mic_context = context;
        mic_active = true;
    }
    return mic_result;
}
void mic_stream_to_phone_stop(void) {
    assert(mic_active);
    mic_active = false;
    mic_stops++;
}
static void mic_started(void) {
    assert(mic_active && handlers.started);
    handlers.started(mic_context);
}
static void mic_stopped(MicStreamStopReason reason) {
    assert(mic_active && handlers.stopped);
    mic_active = false;
    handlers.stopped(reason, mic_context);
}
int persist_read_data(uint32_t key, void *data, size_t size) {
    assert(key == 102 && size == sizeof(voice_marker));
    memcpy(data, voice_marker, size);
    return (int)size;
}
int persist_write_data(uint32_t key, const void *data, size_t size) {
    assert(key == 102 && size == sizeof(voice_marker));
    if (write_fails) return -1;
    memcpy(voice_marker, data, size);
    return (int)size;
}

void app_message_register_inbox_received(AppMessageCallback f) { inbox = f; }
void app_message_register_outbox_sent(AppMessageCallback f) { sent = f; }
void app_message_register_outbox_failed(FailedCallback f) { failed = f; }
void app_message_deregister_callbacks(void) { inbox = sent = NULL; failed = NULL; }
int app_message_open(uint32_t in, uint32_t send) { assert(in == 128 && send == 128); return 0; }
int app_message_outbox_begin(DictionaryIterator **output) { *output = &out; return 0; }
int app_message_outbox_send(void) { assert(!pending); pending = true; return 0; }
Tuple *dict_read_first(DictionaryIterator *in) { return in->item; }
Tuple *dict_read_next(DictionaryIterator *in) { (void)in; return NULL; }
int dict_write_data(DictionaryIterator *output, uint32_t key, const uint8_t *data, uint16_t n) {
    assert(output == &out && key == 1 && n <= sizeof(bytes.data));
    frame.length = n;
    memcpy(bytes.data, data, n);
    return 0;
}
void connection_service_subscribe(ConnectionHandlers handlers) { connection = handlers; }
bool connection_service_peek_pebble_app_connection(void) { return connected; }
void connection_service_unsubscribe(void) { connection = (ConnectionHandlers){0}; }
bool persist_exists(uint32_t key) { return key == 102 ? voice_marker[0] != 0 : store != 0; }
int32_t persist_read_int(uint32_t key) { (void)key; return store; }
int persist_write_int(uint32_t key, int32_t value) {
    (void)key;
    if (write_fails) return -1;
    store = value;
    return sizeof(value);
}
AppTimer *app_timer_register(uint32_t interval, void (*cb)(void *), void *ctx) {
    assert(!ctx);
    if (fail_timer) return NULL;
    if (interval == 4000) {
        assert(!quick.fire);
        quick.fire = cb;
        return &quick;
    }
    assert(!timer.fire);
    timer_ms = interval;
    timer.fire = cb;
    return &timer;
}
void app_timer_cancel(AppTimer *t) { t->fire = NULL; }
static uint32_t wall_ms = 1000;
uint16_t time_ms(time_t *s, uint16_t *ms) {
    *s = wall_ms / 1000;
    *ms = wall_ms % 1000;
    return *ms;
}
static void repaint(void) {}

static void phone(int type, uint32_t sid, int seq, const char *json) {
    LhTx msg;
    Value packet;
    Tuple tuple = {.key = 1, .value = &packet};
    DictionaryIterator it = {.item = &tuple};
    assert(lh_tx_init(&msg, type, sid, seq, json, strlen(json), type == LH_HELLO ? 32 : 96));
    for (int i = 0; i < msg.count; ++i) {
        tuple.length = lh_tx_frame(&msg, i, packet.data, sizeof(packet.data));
        assert(tuple.length);
        inbox(&it, NULL);
    }
}

static void drain_message(int type, uint32_t sid, int seq, const char *json) {
    LhTx msg;
    uint8_t expected[96];
    assert(lh_tx_init(&msg, type, sid, seq, json, strlen(json), type == LH_HELLO ? 32 : 96));
    for (int i = 0; i < msg.count; i++) {
        assert(pending && frame.length == lh_tx_frame(&msg, i, expected, sizeof(expected)));
        assert(!memcmp(bytes.data, expected, frame.length));
        pending = false;
        sent(&out, NULL);
    }
}

static void check_watch_message(int type, uint32_t sid, int seq, const char *json) {
    drain_message(type, sid, seq, json);
    assert(!pending);
}

static void connect_demo(int sid) {
    phone(LH_HELLO, sid, 1, "{\"role\":\"phone\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"demo-m01\"]}");
    assert(!ui.linked);
    check_watch_message(LH_HELLO, sid, 1, "{\"role\":\"watch\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"demo-m01\"]}");
    assert(ui.linked && !timer.fire);
}

static Effect tap(Key key) { return ui_press(&ui, key, false); }
static Effect hold(Key key) { return ui_press(&ui, key, true); }

static void confirm_demo(void) {
    ui_home(&ui);
    hold(DOWN);
    assert(ui.screen == ASK && ui.armed && !pending);
    assert(tap(MIDDLE) == SEND_DEMO && ui.screen == DOING && !ui.armed);
    bridge_submit();
}

static void check_clock(void) {
    FuzzyTime fuzzy = fuzzy_time(11, 35);
    assert(!strcmp(fuzzy.first, "twenty") && !strcmp(fuzzy.second, "five to"));
    assert(!strcmp(fuzzy.hour, "twelve"));
    assert(!strcmp(fuzzy_time(8, 55).first, "getting"));
    assert(!strcmp(fuzzy_time(8, 55).hour, "nine"));
    assert(!strcmp(fuzzy_time(12, 45).hour, "one"));
    assert(!strcmp(fuzzy_time(23, 58).hour, "twelve"));
    assert(!strcmp(fuzzy_time(23, 58).first, ""));
    for (int m = 0; m < 1440; m++) {
        fuzzy = fuzzy_time(m / 60, m % 60);
        assert(*fuzzy.hour && strlen(fuzzy.hour) <= 6);
        assert(strlen(fuzzy.first) <= 7 && strlen(fuzzy.second) <= 9);
    }
}

static void offline(void) {
    assert(ui.screen == NOW && !pending && !ui.linked);
    tap(BACK); assert(ui.screen == EXACT && tap(BACK) == EXIT_APP);
    ui_home(&ui);
    hold(UP); assert(ui.screen == RECORD_INFO); tap(BACK);
    hold(BACK); assert(ui.screen == MUSIC_INFO); tap(BACK);
    tap(DOWN); assert(ui.screen == DOING && ui.progress == IDLE); tap(BACK);
    tap(MIDDLE); assert(ui.screen == MENU);
    tap(UP); assert(tap(MIDDLE) == EXIT_APP);
    ui_home(&ui);
    tap(UP); assert(ui.screen == UP_NEXT);
    tap(MIDDLE); assert(ui.screen == ASK && !ui.armed);
    assert(tap(MIDDLE) == REDRAW && ui.screen == PREVIEW);
    for (int i = 0; i < SLIDE_COUNT; i++) {
        assert(ui.cursor == i && slides[i].citation[0]);
        tap(DOWN);
    }
    assert(ui.cursor == 0 && !pending && !store);
    tap(BACK);
}

static void exchange(void) {
    phone(LH_HELLO, 80, 1, "{\"role\":\"phone\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"mic\"]}");
    assert(!pending && !ui.linked);
    hold(DOWN);
    connect_demo(81);
    // A link arriving during the local preview must not repurpose Middle.
    assert(tap(MIDDLE) == REDRAW && !pending && ui.screen == PREVIEW);
    confirm_demo();
    assert(store == 5 && pending);
    check_watch_message(LH_REQUEST, 81, 2, "{\"requestId\":\"watch-A-1\",\"op\":\"slides\",\"source\":\"e7\"}");
    assert(ui.progress == WAITING && timer.fire);
    phone(LH_RECEIPT, 82, 2, "{\"requestId\":\"watch-A-1\",\"job\":\"j2\",\"event\":1,\"state\":\"queued\"}");
    assert(ui.progress == WAITING);
    phone(LH_RECEIPT, 81, 2, "{\"requestId\":\"watch-A-1\",\"job\":\"j2\",\"event\":1,\"state\":\"queued\"}");
    assert(ui.progress == QUEUED && store == 4);
    phone(LH_STATUS, 81, 3, "{\"job\":\"j2\",\"event\":2,\"state\":\"ready\",\"label\":\"Draft ready\"}");
    assert(ui.progress == READY && !timer.fire && !pending && !ui.linked);
    tap(MIDDLE); assert(ui.screen == PREVIEW);
}

static void review_and_gap(void) {
    connect_demo(91);
    confirm_demo();
    pending = false;
    sent(&out, NULL);
    phone(LH_ERROR, 91, 2, "{\"requestId\":\"watch-A-2\",\"code\":\"INPUT_REQUIRED\"}");
    assert(ui.progress == REJECTED && !timer.fire && !ui.linked);
    connect_demo(92);
    confirm_demo();
    pending = false;
    sent(&out, NULL);
    phone(LH_RECEIPT, 92, 2, "{\"requestId\":\"watch-A-3\",\"job\":\"j7\",\"event\":1,\"state\":\"queued\"}");
    assert(ui.progress == QUEUED);
    phone(LH_STATUS, 92, 3, "{\"job\":\"wrong\",\"event\":2,\"state\":\"ready\"}");
    phone(LH_STATUS, 92, 4, "{\"job\":\"j7\",\"event\":1,\"state\":\"ready\"}");
    assert(ui.progress == QUEUED);
    phone(LH_STATUS, 92, 5, "{\"job\":\"j7\",\"event\":3,\"state\":\"ready\"}");
    assert(ui.progress == REVIEW && !ui.linked && !timer.fire);
    bridge_close();
    ui = (LifeUi){0};
    store = 4;
    bridge_open(&ui, repaint);
}

static void recovery(void) {
    connect_demo(82);
    confirm_demo();
    assert(store == 9);
    pending = false;
    failed(&out, -1, NULL);
    assert(ui.progress == RETRY && !ui.linked);
    bridge_close();
    ui = (LifeUi){0};
    bridge_open(&ui, repaint);
    assert(ui.progress == RETRY && !pending);
    connect_demo(83);
    confirm_demo();
    assert(store == 10);
    check_watch_message(LH_REQUEST, 83, 2, "{\"requestId\":\"watch-A-2\",\"op\":\"slides\",\"source\":\"e7\"}");
    phone(LH_RECEIPT, 83, 2, "{\"requestId\":\"watch-A-1\",\"job\":\"j3\",\"event\":1,\"state\":\"queued\"}");
    assert(ui.progress == WAITING);
    void (*fire)(void *) = timer.fire;
    timer.fire = NULL;
    fire(NULL);
    assert(ui.progress == UNKNOWN && !ui.linked && !pending);
    connect_demo(84);
    ui_home(&ui);
    hold(DOWN);
    assert(ui.screen == DOING && tap(MIDDLE) == REDRAW && !pending);
    connection.pebble_app_connection_handler(false);
    bridge_close();
    ui = (LifeUi){0};
    store = 0;
    write_fails = true;
    bridge_open(&ui, repaint);
    connect_demo(85);
    confirm_demo();
    assert(ui.progress == STORAGE_ERROR && !pending);
}

static void fire_timer(void) {
    void (*f)(void *) = timer.fire;
    assert(f);
    timer.fire = NULL;
    f(NULL);
}

static void connect_voice(uint32_t sid) {
    phone(LH_HELLO, sid, 1, "{\"role\":\"phone\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"voice-v1\"]}");
    assert(!ui.voice_link);
    drain_message(LH_HELLO, sid, 1, "{\"role\":\"watch\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"voice-v1\"]}");
    assert(ui.voice_link && !ui.linked && !mic_active);
}

static void voice_hold(bool ask) {
    ui_home(&ui);
    assert(hold(ask ? DOWN : UP) == (ask ? START_ASK : START_NOTE));
    bridge_record(ask);
}

static void voice_saved(void) {
    phone(LH_HELLO, 80, 1, "{\"role\":\"phone\",\"limit\":96,\"lastSeen\":0,\"caps\":[\"voice-v1\",\"demo-m01\"]}");
    assert(!ui.voice_link && !pending);
    connect_voice(81);
    tap(MIDDLE); tap(MIDDLE);
    assert(ui.screen == ASK_INFO && !pending && !mic_starts);
    tap(MIDDLE); tap(DOWN);
    assert(ui.screen == DOING);
    tap(MIDDLE);
    assert(ui.screen == NOW && !pending && !mic_starts);
    phone(LH_STATUS, 81, 2, "{\"requestId\":\"v-81-1\",\"state\":\"armed\"}");
    assert(!mic_starts && ui.capture == CAP_IDLE);
    voice_hold(false);
    assert(!mic_starts && !ui.ask && ui.capture == CAP_ARMING);
    assert(hold(UP) == REDRAW && tap(MIDDLE) == REDRAW);
    check_watch_message(LH_REQUEST, 81, 2, "{\"requestId\":\"v-81-1\",\"op\":\"note\"}");
    phone(LH_STATUS, 81, 3, "{\"requestId\":\"v-81-2\",\"state\":\"armed\"}");
    phone(LH_STATUS, 82, 4, "{\"requestId\":\"v-81-1\",\"state\":\"armed\"}");
    assert(!mic_starts);
    phone(LH_STATUS, 81, 4, "{\"requestId\":\"v-81-1\",\"state\":\"armed\"}");
    assert(mic_starts == 1 && ui.capture == CAP_STARTING && timer_ms == 10000);
    assert(tap(MIDDLE) == REDRAW); // no save until started
    mic_started();
    assert(ui.capture == CAP_RECORDING && bridge_seconds_left() == 20 && timer_ms == 19500);
    phone(LH_RECEIPT, 81, 5, "{\"requestId\":\"v-81-1\",\"job\":\"j\",\"event\":1,\"state\":\"queued\"}");
    assert(ui.capture == CAP_RECORDING);
    assert(tap(MIDDLE) == FINISH_RECORDING);
    bridge_finish();
    assert(!mic_active && mic_stops == 1 && voice_marker[1] == 81);
    check_watch_message(LH_REQUEST, 81, 3, "{\"requestId\":\"v-81-1\",\"op\":\"finish\"}");
    phone(LH_RECEIPT, 81, 6, "{\"requestId\":\"v-81-1\",\"job\":\"bad!\",\"event\":1,\"state\":\"queued\"}");
    assert(ui.capture == CAP_SAVING && timer.fire);
    phone(LH_RECEIPT, 81, 7, "{\"requestId\":\"v-81-1\",\"job\":\"j\",\"event\":1,\"state\":\"queued\"}");
    assert(ui.capture == CAP_SAVED && !voice_marker[1] && !timer.fire);
    tap(MIDDLE);
    assert(ui.screen == NOW);
    tap(DOWN);
    assert(ui.screen == CAPTURE && ui.capture == CAP_SAVED);
}

static void voice_recovery(void) {
    voice_hold(true);
    assert(ui.ask && ui.capture == CAP_ARMING);
    // Arm arrives ahead of final ACK. No local microphone until both have arrived.
    phone(LH_STATUS, 81, 8, "{\"requestId\":\"v-81-2\",\"state\":\"armed\"}");
    assert(!mic_active);
    check_watch_message(LH_REQUEST, 81, 4, "{\"requestId\":\"v-81-2\",\"op\":\"ask\"}");
    mic_started();
    assert(ui.capture == CAP_RECORDING && bridge_seconds_left() == 12 && timer_ms == 11500);
    wall_ms += 11000;
    assert(bridge_seconds_left() == 1);
    wall_ms += 500;
    fire_timer();
    assert(ui.capture == CAP_CONFIRM && !pending && !mic_active && timer_ms == 10000);
    wall_ms -= 1; // A clock read just before the confirmation start must not show zero.
    assert(bridge_seconds_left() == 10);
    wall_ms += 2001;
    assert(bridge_seconds_left() == 8);
    wall_ms -= 1500;
    assert(bridge_seconds_left() == 8);
    wall_ms += 20000;
    assert(bridge_seconds_left() == 8 && timer.fire && timer_ms == 10000);
    wall_ms -= 17500;
    assert(bridge_seconds_left() == 7);
    assert(tap(MIDDLE) == FINISH_RECORDING);
    bridge_finish();
    check_watch_message(LH_REQUEST, 81, 5, "{\"requestId\":\"v-81-2\",\"op\":\"finish\"}");
    fire_timer();
    assert(ui.capture == CAP_UNKNOWN && voice_marker[1] == 81 && !ui.voice_link);
    bridge_close();
    ui = (LifeUi){0};
    bridge_open(&ui, repaint);
    connect_voice(82);
    assert(ui.capture == CAP_LOOKUP && ui.ask && !mic_active);
    check_watch_message(LH_REQUEST, 82, 2, "{\"requestId\":\"v-81-2\",\"op\":\"lookup\"}");
    phone(LH_RECEIPT, 82, 2, "{\"requestId\":\"v-81-2\",\"job\":\"j2\",\"event\":1,\"state\":\"queued\"}");
    assert(ui.capture == CAP_SAVED && !timer.fire && !voice_marker[1] && mic_starts == 2);
}

static void voice_cancellation(void) {
    voice_hold(false);
    assert(tap(BACK) == DISCARD_RECORDING);
    bridge_discard();
    assert(ui.capture == CAP_DISCARDED && !mic_active);
    // Cancel while an arm is in the outbox. Its late reply is inert.
    drain_message(LH_REQUEST, 82, 3, "{\"requestId\":\"v-82-3\",\"op\":\"note\"}");
    phone(LH_STATUS, 82, 3, "{\"requestId\":\"v-82-3\",\"state\":\"armed\"}");
    check_watch_message(LH_CANCEL, 82, 4, "{\"requestId\":\"v-82-3\"}");
    assert(!mic_active && !timer.fire);
    voice_hold(false);
    check_watch_message(LH_REQUEST, 82, 5, "{\"requestId\":\"v-82-4\",\"op\":\"note\"}");
    phone(LH_STATUS, 82, 4, "{\"requestId\":\"v-82-4\",\"state\":\"armed\"}");
    mic_started();
    fire_timer();
    fire_timer();
    assert(ui.capture == CAP_DISCARDED && !mic_active);
    check_watch_message(LH_CANCEL, 82, 6, "{\"requestId\":\"v-82-4\"}");
    voice_hold(true);
    check_watch_message(LH_REQUEST, 82, 7, "{\"requestId\":\"v-82-5\",\"op\":\"ask\"}");
    phone(LH_STATUS, 82, 5, "{\"requestId\":\"v-82-5\",\"state\":\"armed\"}");
    assert(mic_active && ui.capture == CAP_STARTING);
    // App loses focus. Late callbacks must not restart the stream.
    bridge_discard();
    ui_home(&ui);
    handlers.started(mic_context);
    assert(!mic_active && ui.capture == CAP_DISCARDED && ui.screen == NOW);
    check_watch_message(LH_CANCEL, 82, 8, "{\"requestId\":\"v-82-5\"}");
}

static void voice_failure(void) {
    voice_hold(false);
    check_watch_message(LH_REQUEST, 82, 9, "{\"requestId\":\"v-82-6\",\"op\":\"note\"}");
    mic_result = MicStreamStartErrBusy;
    phone(LH_STATUS, 82, 6, "{\"requestId\":\"v-82-6\",\"state\":\"armed\"}");
    assert(ui.capture == CAP_BUSY && !mic_active);
    check_watch_message(LH_CANCEL, 82, 10, "{\"requestId\":\"v-82-6\"}");
    mic_result = MicStreamStartOk;
    voice_hold(false);
    check_watch_message(LH_REQUEST, 82, 11, "{\"requestId\":\"v-82-7\",\"op\":\"note\"}");
    phone(LH_STATUS, 82, 7, "{\"requestId\":\"v-82-7\",\"state\":\"armed\"}");
    mic_started();
    mic_stopped(MicStreamStopReasonPhone);
    assert(ui.capture == CAP_DENIED && !mic_active);
    check_watch_message(LH_CANCEL, 82, 12, "{\"requestId\":\"v-82-7\"}");
    voice_hold(false);
    check_watch_message(LH_REQUEST, 82, 13, "{\"requestId\":\"v-82-8\",\"op\":\"note\"}");
    phone(LH_STATUS, 82, 8, "{\"requestId\":\"v-82-8\",\"state\":\"armed\"}");
    mic_started();
    connection.pebble_app_connection_handler(false);
    assert(!mic_active && !ui.voice_link && ui.capture == CAP_INTERRUPTED);
    connect_voice(83);
    assert(!pending);
    voice_hold(false);
    check_watch_message(LH_REQUEST, 83, 2, "{\"requestId\":\"v-83-9\",\"op\":\"note\"}");
    phone(LH_STATUS, 83, 2, "{\"requestId\":\"v-83-9\",\"state\":\"armed\"}");
    fail_timer = true;
    mic_started();
    assert(!mic_active && !ui.voice_link && ui.capture == CAP_INTERRUPTED);
    fail_timer = false;
    connect_voice(84);
    voice_hold(false);
    check_watch_message(LH_REQUEST, 84, 2, "{\"requestId\":\"v-84-10\",\"op\":\"note\"}");
    phone(LH_STATUS, 84, 2, "{\"requestId\":\"v-84-10\",\"state\":\"armed\"}");
    mic_started();
    write_fails = true;
    bridge_finish();
    assert(!mic_active && !voice_marker[1] && ui.capture == CAP_STORAGE);
    check_watch_message(LH_CANCEL, 84, 3, "{\"requestId\":\"v-84-10\"}");
    voice_hold(true);
    assert(!pending && !mic_active);
}

static void voice_limits(void) {
    bridge_close();
    ui = (LifeUi){0};
    write_fails = false;
    voice_marker[0] = UINT32_MAX - 1;
    bridge_open(&ui, repaint);
    connect_voice(UINT32_MAX);
    voice_hold(false);
    check_watch_message(LH_REQUEST, UINT32_MAX, 2,
        "{\"requestId\":\"v-4294967295-4294967295\",\"op\":\"note\"}");
    // A missing arm cancels the capture. A late arm cannot revive it.
    fire_timer();
    check_watch_message(LH_CANCEL, UINT32_MAX, 3, "{\"requestId\":\"v-4294967295-4294967295\"}");
    phone(LH_STATUS, UINT32_MAX, 2,
        "{\"requestId\":\"v-4294967295-4294967295\",\"state\":\"armed\"}");
    assert(ui.capture == CAP_INTERRUPTED && !mic_active && !timer.fire);
    voice_hold(true);
    assert(ui.capture == CAP_STORAGE && !mic_active && !pending);
    // A lost lookup after a saved clip is never blindly replayed.
    bridge_close();
    ui = (LifeUi){0};
    voice_marker[0] = 11;
    voice_marker[1] = 85;
    bridge_open(&ui, repaint);
    connect_voice(86);
    check_watch_message(LH_REQUEST, 86, 2, "{\"requestId\":\"v-85-11\",\"op\":\"lookup\"}");
    fire_timer();
    bridge_close();
    ui = (LifeUi){0};
    bridge_open(&ui, repaint);
    connect_voice(87);
    assert(ui.capture == CAP_UNKNOWN && !pending && !mic_active);
    voice_hold(true);
    check_watch_message(LH_REQUEST, 87, 2, "{\"requestId\":\"v-87-12\",\"op\":\"ask\"}");
    phone(LH_STATUS, 87, 2, "{\"requestId\":\"v-87-12\",\"state\":\"armed\"}");
    mic_started();
    bridge_close();
    assert(!mic_active && !pending && !timer.fire && !voice_marker[1]);
}

static void fresh_launch(void) {
    assert(!pending && !mic_active && !quick.fire && !timer.fire);
    ui = (LifeUi){0};
    memset(voice_marker, 0, sizeof(voice_marker));
    bridge_open(&ui, repaint);
    bridge_quick_launch();
}

static void quick_deadline(void) {
    assert(quick.fire);
    void (*f)(void *) = quick.fire;
    quick.fire = NULL;
    f(NULL);
}

static void quick_launch(void) {
    int starts = mic_starts;
    for (int why = 0; why <= APP_LAUNCH_SMARTSTRAP; why++) {
        for (int gesture = 0; gesture <= APP_QUICK_LAUNCH_ACTION_COMBO; gesture++) {
            for (int key = 0; key < 4; key++) {
                reason = (AppLaunchReason)why;
                action = (AppQuickLaunchAction)gesture;
                button = (ButtonId)key;
                fresh_launch();
                bool intended = reason == APP_LAUNCH_QUICK_LAUNCH &&
                    action == APP_QUICK_LAUNCH_ACTION_HOLD &&
                    (button == BUTTON_ID_UP || button == BUTTON_ID_DOWN);
                assert((ui.screen == CAPTURE) == intended && !!quick.fire == intended);
                if (intended) assert(ui.ask == (button == BUTTON_ID_DOWN));
                assert(!pending && mic_starts == starts);
                bridge_close();
            }
        }
    }
    reason = APP_LAUNCH_QUICK_LAUNCH;
    action = APP_QUICK_LAUNCH_ACTION_HOLD;
    button = BUTTON_ID_DOWN;
    connected = false;
    fresh_launch();
    assert(ui.screen == NOW && !quick.fire);
    connected = true;
    connect_voice(81);
    assert(!pending);
    bridge_close();
    fail_timer = true;
    fresh_launch();
    assert(ui.screen == NOW && !quick.fire);
    fail_timer = false;
    bridge_close();
    fresh_launch();
    connect_demo(82);
    assert(ui.screen == NOW && !quick.fire && !pending);
    bridge_close();

    // Every cancellation during setup consumes the original launch permanently.
    for (int i = 0; i < 5; ++i) {
        fresh_launch();
        assert(ui.capture == CAP_LINKING && !ui.voice_link && !pending);
        assert(tap(MIDDLE) == REDRAW && ui.screen == CAPTURE);
        switch (i) {
            case 0: assert(tap(BACK) == DISCARD_RECORDING); bridge_discard(); break;
            case 1: bridge_discard(); ui_home(&ui); break; // focus loss
            case 2: connection.pebble_app_connection_handler(false); break;
            case 3: quick_deadline(); break;
            case 4: wall_ms += 4000; break; // callback delayed while HELLO is arriving
        }
        bridge_quick_launch(); // ignored even if called again
        connect_voice(90);
        assert(ui.screen == NOW && ui.capture == CAP_IDLE && !quick.fire && !pending);
        bridge_close();
    }
    ui = (LifeUi){0};
    voice_marker[0] = 17;
    voice_marker[1] = 99;
    bridge_open(&ui, repaint);
    bridge_quick_launch();
    assert(ui.screen == NOW && !quick.fire);
    connect_voice(91);
    check_watch_message(LH_REQUEST, 91, 2, "{\"requestId\":\"v-99-17\",\"op\":\"lookup\"}");
    assert(ui.capture == CAP_LOOKUP && !quick.fire && mic_starts == starts);
    bridge_close();

    for (int i = 0; i < 3; ++i) {
        fresh_launch();
        connect_voice(92);
        assert(ui.capture == CAP_ARMING && quick.fire && !mic_active);
        check_watch_message(LH_REQUEST, 92, 2, "{\"requestId\":\"v-92-1\",\"op\":\"ask\"}");
        if (i == 0) quick_deadline();
        if (i == 1) wall_ms -= 1;
        phone(LH_STATUS, 92, 2, "{\"requestId\":\"v-92-1\",\"state\":\"armed\"}");
        if (i == 2) {
            assert(mic_active && ui.capture == CAP_STARTING);
            quick_deadline();
            handlers.started(mic_context);
        }
        assert(!mic_active && !quick.fire);
        check_watch_message(LH_CANCEL, 92, 3, "{\"requestId\":\"v-92-1\"}");
        bridge_close();
    }
    assert(mic_starts == starts + 1);
    for (int ask = 0; ask <= 1; ++ask) {
        button = ask ? BUTTON_ID_DOWN : BUTTON_ID_UP;
        fresh_launch();
        connect_voice(93);
        assert(ui.capture == CAP_ARMING && quick.fire && !mic_active);
        check_watch_message(LH_REQUEST, 93, 2, ask ?
            "{\"requestId\":\"v-93-1\",\"op\":\"ask\"}" :
            "{\"requestId\":\"v-93-1\",\"op\":\"note\"}");
        phone(LH_STATUS, 93, 2, "{\"requestId\":\"v-93-1\",\"state\":\"armed\"}");
        assert(ui.capture == CAP_STARTING && mic_active && quick.fire);
        wall_ms += 3999;
        mic_started();
        assert(ui.capture == CAP_RECORDING && ui.ask == ask && !quick.fire);
        assert(timer_ms == (ask ? 11500u : 19500u));
        assert(tap(BACK) == DISCARD_RECORDING);
        bridge_discard();
        check_watch_message(LH_CANCEL, 93, 3, "{\"requestId\":\"v-93-1\"}");
        assert(!mic_active && !quick.fire && !timer.fire);
        bridge_close();
    }
    assert(mic_starts == starts + 3);
    puts("Quick Launch passed: all launch combinations, recovery, cancellation, expiry, note, Ask");
}

int main(void) {
    check_clock();
    bridge_open(&ui, repaint);
    offline();
    exchange();
    review_and_gap();
    recovery();
    bridge_close();
    ui = (LifeUi){0};
    write_fails = false;
    bridge_open(&ui, repaint);
    voice_saved();
    voice_recovery();
    voice_cancellation();
    voice_failure();
    voice_limits();
    quick_launch();
    puts("Voice passed: intent, permission, TTL, explicit finish, discard, interruption, lookup");
    puts("Watch logic passed: clock, buttons, local preview, demo exchange, retry, storage");
    return 0;
}
