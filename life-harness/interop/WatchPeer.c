// Reuse the existing Pebble test doubles and physical button helpers. The
// bridge, UI and wire codec are linked from the unmodified watch sources.
#ifdef NDEBUG
#error "This test requires assertions and their side effects"
#endif
#define main standalone_watch_tests
#include "app_test.c"
#undef main

// Host-only stream convention. Each packet carries a single byte of length
// followed by the raw AppMessage value. Zero marks the end of a message.
static void receive_phone(void) {
    Value packet;
    Tuple tuple = {.key = 1, .type = TUPLE_BYTE_ARRAY, .value = &packet};
    DictionaryIterator it = {.item = &tuple};
    int size;
    while ((size = getchar()) != 0) {
        assert(size > 0 && (size_t)size <= sizeof(packet.data));
        tuple.length = (uint16_t)size;
        assert(fread(packet.data, 1, tuple.length, stdin) == tuple.length);
        inbox(&it, NULL);
    }
}

static void emit_watch(void) {
    assert(pending);
    while (pending) {
        assert(frame.length > 0 && frame.length <= sizeof(bytes.data));
        assert(putchar(frame.length) != EOF);
        assert(fwrite(bytes.data, 1, frame.length, stdout) == frame.length);
        // The HELLO ACK can synchronously enqueue a recovery REQUEST.
        // Delimit logical messages even when the next outbox call is pending.
        assert(frame.length > LH_WIRE_HEADER);
        unsigned part_no = bytes.data[10] + 256u * bytes.data[11];
        unsigned parts = bytes.data[12] + 256u * bytes.data[13];
        pending = false;
        sent(&out, NULL);
        if (part_no + 1 == parts) break;
    }
    assert(putchar(0) != EOF && fflush(stdout) == 0);
}

static void start_voice_capture(bool ask) {
    ui_home(&ui);
    assert(hold(ask ? DOWN : UP) == (ask ? START_ASK : START_NOTE));
    bridge_record(ask);
    assert(ui.capture == CAP_ARMING && !mic_active);
    emit_watch();
    receive_phone();
    assert(ui.capture == CAP_STARTING && mic_active);
    mic_started();
    assert(ui.capture == CAP_RECORDING);
}

static void confirm_voice_capture(void) {
    assert(tap(MIDDLE) == FINISH_RECORDING);
    bridge_finish();
    emit_watch();
    assert(!mic_active && ui.capture == CAP_SAVING);
}

static void exchange_voice(void) {
    ui = (LifeUi){0};
    bridge_open(&ui, repaint);
    receive_phone();
    emit_watch();
    assert(ui.voice_link && !mic_active && !pending);

    start_voice_capture(false);
    confirm_voice_capture();
    receive_phone();
    assert(ui.capture == CAP_SAVED && !timer.fire);

    start_voice_capture(true);
    assert(tap(BACK) == DISCARD_RECORDING);
    bridge_discard();
    emit_watch();
    receive_phone();
    assert(ui.capture == CAP_DISCARDED && !mic_active);

    start_voice_capture(true);
    confirm_voice_capture();
    // The receipt gets lost after storage. Simulate an app restart with
    // only persistent watch data and let the bridge recover by request ID.
    bridge_close();
    ui = (LifeUi){0};
    bridge_open(&ui, repaint);
    assert(ui.capture == CAP_UNKNOWN);
    receive_phone();
    emit_watch();  // HELLO
    assert(pending && ui.capture == CAP_LOOKUP);
    emit_watch();  // lookup
    receive_phone();
    assert(ui.capture == CAP_SAVED && !timer.fire && !mic_active);
    assert(mic_starts == 3 && mic_stops == 3);
    bridge_close();
}

int main(void) {
    bridge_open(&ui, repaint);
    receive_phone();  // HELLO
    emit_watch();     // HELLO
    assert(ui.linked && !timer.fire);
    confirm_demo();   // Hold Down, then press Middle.
    emit_watch();     // REQUEST
    assert(ui.progress == WAITING && timer.fire);
    receive_phone();  // RECEIPT
    assert(ui.progress == QUEUED && timer.fire && !pending);
    receive_phone();  // STATUS
    assert(ui.progress == READY && !timer.fire && !pending);
    tap(MIDDLE);
    assert(ui.screen == PREVIEW);
    bridge_close();
    exchange_voice();
    assert(getchar() == EOF && !ferror(stdin));
    return 0;
}
