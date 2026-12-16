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
        pending = false;
        sent(&out, NULL);
    }
    assert(putchar(0) != EOF && fflush(stdout) == 0);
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
    assert(getchar() == EOF && !ferror(stdin));
    bridge_close();
    return 0;
}
