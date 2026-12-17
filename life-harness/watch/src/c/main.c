#include <pebble.h>
#include "demo_bridge.h"

static Window *window;
static Layer *canvas;
static LifeUi ui;
static AppTimer *exact_timer;
static bool focused = true;
static int width, height, inset;

static GColor accent(void) {
#ifdef PBL_COLOR
    return GColorFromRGB(255, 255, 0);
#else
    return GColorWhite;
#endif
}

static void line(GContext *ctx, const char *s, int y, const char *font, GColor ink) {
    graphics_context_set_text_color(ctx, ink);
    graphics_draw_text(ctx, s, fonts_get_system_font(font),
                       GRect(inset, y, width - inset * 2, 39),
                       GTextOverflowModeTrailingEllipsis, GTextAlignmentLeft, NULL);
}

static void bar(GContext *ctx, int x, int y, int w, int h, GColor color) {
    graphics_context_set_fill_color(ctx, color);
    graphics_fill_rect(ctx, GRect(x, y, w, h), 0, GCornerNone);
}

static void header(GContext *ctx, const char *text) {
    line(ctx, text, inset - 5, FONT_KEY_GOTHIC_14_BOLD, accent());
    // A small stack of pages, kept legible in one bit.
    int right = width - inset;
    bar(ctx, right - 16, inset, 11, 13, accent());
    bar(ctx, right - 14, inset + 3, 7, 2, GColorBlack);
    bar(ctx, right - 14, inset + 7, 5, 2, GColorBlack);
    bar(ctx, right - 3, inset + 4, 2, 13, accent());
    bar(ctx, right - 12, inset + 15, 11, 2, accent());
}

static void footer(GContext *ctx, const char *text) {
    int bottom = height - inset;
    bar(ctx, inset, bottom - 27, width - inset * 2, 1, GColorWhite);
    line(ctx, text, bottom - 23, FONT_KEY_GOTHIC_18_BOLD, accent());
}

static void card(GContext *ctx, const char *label, const char *title,
                 const char *detail, const char *action) {
    header(ctx, label);
    const char *font = width <= 144 && strlen(title) > 11 ?
                       FONT_KEY_GOTHIC_18_BOLD : FONT_KEY_GOTHIC_24_BOLD;
    line(ctx, title, height / 2 - 41, font, GColorWhite);
    line(ctx, detail, height / 2 - 6, FONT_KEY_GOTHIC_18, GColorWhite);
    footer(ctx, action);
}

static void draw_clock(GContext *ctx) {
    time_t now = time(NULL);
    struct tm *local = localtime(&now);
    if (!local) return;
    if (ui.screen == EXACT) {
        char text[12];
        strftime(text, sizeof(text), clock_is_24h_style() ? "%H:%M" : "%I:%M %p", local);
        line(ctx, text, height / 2 - 18, FONT_KEY_GOTHIC_28_BOLD, GColorWhite);
        return;
    }
    FuzzyTime fuzzy = fuzzy_time(local->tm_hour, local->tm_min);
    int y = height / 2 - 18;
    if (fuzzy.first[0]) {
        line(ctx, fuzzy.first, y - 28, FONT_KEY_GOTHIC_28, GColorWhite);
        line(ctx, fuzzy.second, y, FONT_KEY_GOTHIC_28, GColorWhite);
        y += 28;
    }
    line(ctx, fuzzy.hour, y, FONT_KEY_GOTHIC_28_BOLD, GColorWhite);
}

static void draw_menu(GContext *ctx) {
    header(ctx, "LIFE HARNESS");
    int row = (height - inset * 2 - 23) / MENU_COUNT;
    for (int i = 0; i < MENU_COUNT; i++) {
        int y = inset + 23 + i * row;
        bool selected = i == ui.cursor;
        if (selected) bar(ctx, inset - 4, y, width - inset * 2 + 8, row, accent());
        line(ctx, menu_labels[i], y + row / 2 - 12, FONT_KEY_GOTHIC_18_BOLD,
             selected ? GColorBlack : GColorWhite);
    }
}

static void draw_preview(GContext *ctx) {
    const Slide *slide = &slides[ui.cursor];
    char label[24];
    snprintf(label, sizeof(label), "DEMO   %s", slide->kind);
    header(ctx, label);
    const int gap = 3;
    const int w = (width - 2 * inset + gap) / SLIDE_COUNT;
    for (int i = 0; i < SLIDE_COUNT; ++i) {
        bar(ctx, inset + i * w, inset + 22, w - gap, i == ui.cursor ? 4 : 1,
            i == ui.cursor ? accent() : GColorWhite);
    }
    int y = height / 2 - 41;
    line(ctx, slide->line1, y, FONT_KEY_GOTHIC_18_BOLD, GColorWhite);
    line(ctx, slide->line2, y + 22, FONT_KEY_GOTHIC_18_BOLD, GColorWhite);
    line(ctx, slide->line3, y + 44, FONT_KEY_GOTHIC_18_BOLD, GColorWhite);
    footer(ctx, slide->citation);
}

static void draw_doing(GContext *ctx) {
    if (ui.voice_link) {
        card(ctx, "DOING", "All clear", "Hold Up for note", "Clock");
        return;
    }
    const char *label = "DOING / DEMO";
    switch (ui.progress) {
        case IDLE:
            card(ctx, "DOING", "All clear", ui.linked ? "Demo available" : "Offline", "Try Ask");
            break;
        case WAITING: card(ctx, label, "Waiting", "Awaiting receipt", "Clock"); break;
        case QUEUED: card(ctx, label, "Queued", "Product review", "Clock"); break;
        case READY: card(ctx, label, "Demo ready", "Product review", "Sample slides"); break;
        case STORAGE_ERROR: card(ctx, label, "Storage issue", "Check watch", "Clock"); break;
        case RETRY: card(ctx, label, "No receipt", ui.linked ? "Same request" : "Reconnect phone",
                         ui.linked ? "Review retry" : "Clock"); break;
        case UNKNOWN: card(ctx, label, "No receipt", "Check phone", "Clock"); break;
        case REJECTED: card(ctx, label, "Need input", "Choose on phone", "Clock"); break;
        case REVIEW: card(ctx, label, "Check phone", "Status unclear", "Clock"); break;
    }
}

static void draw_capture(GContext *ctx) {
    const char *label = ui.ask ? "ASK" : "VOICE NOTE";
    switch (ui.capture) {
        case CAP_LINKING: case CAP_ARMING: case CAP_STARTING:
            card(ctx, label, "Connecting", "Wait to speak", "Back cancels");
            break;
        case CAP_RECORDING: case CAP_CONFIRM: {
            bool live = ui.capture == CAP_RECORDING;
            char timer[24];
            snprintf(timer, sizeof(timer), "%us left", bridge_seconds_left());
            const char *recording = ui.ask ? "ASK / RECORDING" : "NOTE / RECORDING";
            line(ctx, live ? recording : "MIC OFF", inset - 3, FONT_KEY_GOTHIC_14_BOLD, accent());
            line(ctx, timer, height / 2 - 35, FONT_KEY_GOTHIC_24_BOLD, GColorWhite);
            line(ctx, "Back discards", height / 2 - 3, FONT_KEY_GOTHIC_18, GColorWhite);
            footer(ctx, "Middle saves");
            break;
        }
        case CAP_SAVING: card(ctx, label, "Saving", "Awaiting phone", "Clock"); break;
        case CAP_LOOKUP: card(ctx, label, "Checking", "Last recording", "Clock"); break;
        case CAP_SAVED: card(ctx, label, "Saved locally", "Review on phone", "Clock"); break;
        case CAP_DISCARDED: card(ctx, label, "Discarded", "Mic off", "Clock"); break;
        case CAP_INTERRUPTED: card(ctx, label, "Interrupted", "Not saved", "Clock"); break;
        case CAP_DENIED: card(ctx, label, "Unavailable", "Check phone", "Clock"); break;
        case CAP_BUSY: card(ctx, label, "Busy", "Try again", "Clock"); break;
        case CAP_UNKNOWN: card(ctx, label, "No receipt", "Check phone", "Clock"); break;
        case CAP_STORAGE: card(ctx, label, "Storage issue", "Check watch", "Clock"); break;
        case CAP_IDLE: card(ctx, label, "No notes", "Hold Up to start", "Clock"); break;
    }
}

static void paint(Layer *layer, GContext *ctx) {
    GRect bounds = layer_get_bounds(layer);
    width = bounds.size.w;
    height = bounds.size.h;
    inset = width > 160 ? 16 : 9;
    bar(ctx, 0, 0, width, height, GColorBlack);
    if (ui.screen == CAPTURE) height = layer_get_unobstructed_bounds(layer).size.h;
    switch (ui.screen) {
        case CAPTURE: draw_capture(ctx); break;
        case NOW:
        case EXACT: draw_clock(ctx); break;
        case MENU: draw_menu(ctx); break;
        case UP_NEXT: card(ctx, "UP NEXT / DEMO", "Product review", "24 min meeting", "Ask for slides"); break;
        case DOING: draw_doing(ctx); break;
        case PREVIEW: draw_preview(ctx); break;
        case ASK:
            if (ui.armed) {
                card(ctx, "ASK / DEMO", "Product review", "Private slides",
                     ui.progress == RETRY ? "Retry demo" : "Send demo");
            } else {
                card(ctx, "ASK / SAMPLE", "Product review", "Sample slides", "Preview locally");
            }
            break;
        case RECORD_INFO: card(ctx, "VOICE NOTE", "Offline", "Connect phone", "Clock"); break;
        case MUSIC_INFO: card(ctx, "SONG ID", "Unavailable", "No service", "Clock"); break;
        case ASK_INFO: card(ctx, "ASK", "Hold Down", "From the clock", "Clock"); break;
    }
}

static void on_tick(struct tm *local, TimeUnits changed) {
    if (ui.screen == CAPTURE || ui.screen == EXACT || (ui.screen == NOW &&
        (local->tm_min % 5 == 3 || (changed & HOUR_UNIT)))) layer_mark_dirty(canvas);
}

static void redraw(void) {
    static bool ticking;
    bool active = focused && (ui.capture == CAP_RECORDING || ui.capture == CAP_CONFIRM);
    if (ticking != active) {
        ticking = active;
        tick_timer_service_unsubscribe();
        tick_timer_service_subscribe(active ? SECOND_UNIT : MINUTE_UNIT, on_tick);
    }
    if (canvas && focused) layer_mark_dirty(canvas);
}

static void end_exact(void *context) {
    (void)context;
    exact_timer = NULL;
    if (ui.screen == EXACT) ui_home(&ui);
    redraw();
}

static void cancel_exact(void) {
    if (exact_timer) app_timer_cancel(exact_timer);
    exact_timer = NULL;
}

static void focus_changed(bool active) {
    // The compositor announces initial focus after the first frame. Preserve
    // a shortcut already shown on that frame. Only a change resets the UI.
    if (focused == active) return;
    focused = active;
    if (!active) bridge_discard();
    cancel_exact();
    ui_home(&ui);
    redraw();
}

static void will_focus(bool active) {
    if (!active) focus_changed(false);
}

static void handle_button(ClickRecognizerRef recognizer, bool held) {
    if (!focused) return;
    Key key;
    switch (click_recognizer_get_button_id(recognizer)) {
        case BUTTON_ID_BACK: key = BACK; break;
        case BUTTON_ID_UP: key = UP; break;
        case BUTTON_ID_SELECT: key = MIDDLE; break;
        case BUTTON_ID_DOWN: key = DOWN; break;
        default: return;
    }
    Effect effect = ui_press(&ui, key, held);
    if (ui.screen != EXACT || effect == EXIT_APP) cancel_exact();
    if (effect == EXIT_APP) {
        window_stack_pop(false);
        return;
    }
    if (effect == SEND_DEMO) bridge_submit();
    if (effect == START_NOTE || effect == START_ASK) bridge_record(effect == START_ASK);
    if (effect == DISCARD_RECORDING) bridge_discard();
    if (effect == FINISH_RECORDING) bridge_finish();
    if (ui.screen == EXACT && !exact_timer) {
        exact_timer = app_timer_register(5000, end_exact, NULL);
        if (!exact_timer) ui_home(&ui);
    }
    redraw();
}

static void tap(ClickRecognizerRef recognizer, void *context) {
    (void)context;
    handle_button(recognizer, false);
}

static void hold(ClickRecognizerRef recognizer, void *context) {
    (void)context;
    handle_button(recognizer, true);
}

static void configure_buttons(void *context) {
    (void)context;
    const ButtonId ids[] = {BUTTON_ID_BACK, BUTTON_ID_UP, BUTTON_ID_SELECT, BUTTON_ID_DOWN};
    for (size_t i = 0; i < sizeof(ids) / sizeof(ids[0]); i++) {
        window_single_click_subscribe(ids[i], tap);
        // SDK click recognition suppresses the tap when a long click fires.
        if (ids[i] != BUTTON_ID_SELECT) window_long_click_subscribe(ids[i], 450, hold, NULL);
    }
}

int main(void) {
    window = window_create();
    if (!window) return 1;
    ui_home(&ui);
    window_set_background_color(window, GColorBlack);
    Layer *root = window_get_root_layer(window);
    canvas = layer_create(layer_get_bounds(root));
    if (!canvas) {
        window_destroy(window);
        return 1;
    }
    layer_set_update_proc(canvas, paint);
    layer_add_child(root, canvas);
    window_set_click_config_provider(window, configure_buttons);
    bridge_open(&ui, redraw);
    app_focus_service_subscribe_handlers((AppFocusHandlers){
        .will_focus = will_focus, .did_focus = focus_changed
    });
    tick_timer_service_subscribe(MINUTE_UNIT, on_tick);
    window_stack_push(window, false);
    if (focused && window_stack_get_top_window() == window) bridge_quick_launch();
    app_event_loop();
    bridge_close();
    tick_timer_service_unsubscribe();
    app_focus_service_unsubscribe();
    cancel_exact();
    layer_destroy(canvas);
    window_destroy(window);
    return 0;
}
