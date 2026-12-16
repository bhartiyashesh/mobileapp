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
static AppTimer timer;
static int32_t store;
static bool write_fails, pending;
static LifeUi ui;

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
bool connection_service_peek_pebble_app_connection(void) { return true; }
void connection_service_unsubscribe(void) { connection = (ConnectionHandlers){0}; }
bool persist_exists(uint32_t key) { (void)key; return store != 0; }
int32_t persist_read_int(uint32_t key) { (void)key; return store; }
int persist_write_int(uint32_t key, int32_t value) {
    (void)key;
    if (write_fails) return -1;
    store = value;
    return sizeof(value);
}
AppTimer *app_timer_register(uint32_t interval, void (*cb)(void *), void *ctx) {
    assert(interval == 20000 && !ctx);
    timer.fire = cb;
    return &timer;
}
void app_timer_cancel(AppTimer *t) { t->fire = NULL; }
uint16_t time_ms(time_t *s, uint16_t *ms) { *s = 1; *ms = 0; return 0; }
static void repaint(void) {}

static void phone(int type, int sid, int seq, const char *json) {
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

static void check_watch_message(int type, int sid, int seq, const char *json) {
    LhTx msg;
    uint8_t expected[96];
    assert(lh_tx_init(&msg, type, sid, seq, json, strlen(json), type == LH_HELLO ? 32 : 96));
    for (int i = 0; i < msg.count; i++) {
        assert(pending && frame.length == lh_tx_frame(&msg, i, expected, sizeof(expected)));
        assert(!memcmp(bytes.data, expected, frame.length));
        pending = false;
        sent(&out, NULL);
    }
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
    timer.fire(NULL);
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

int main(void) {
    check_clock();
    bridge_open(&ui, repaint);
    offline();
    exchange();
    review_and_gap();
    recovery();
    bridge_close();
    puts("Watch logic passed: clock, buttons, local preview, demo exchange, retry, storage");
    return 0;
}
