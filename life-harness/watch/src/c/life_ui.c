#include "life_ui.h"

const char *const menu_labels[MENU_COUNT] = {
    "Ask", "Up next", "Doing", "Sample slides", "Exit"
};

// Hand-authored synopsis of synthetic Product review m01@1 only.
// The cited speaker and position stay on the same screen as the claim.
const Slide slides[SLIDE_COUNT] = {
    {"SLIDES", "Watch", "requirements", "Up / Down to read", "Product review"},
    {"DECISION", "Time in words.", "Tap Up to see", "what's next.", "Maya   02:14"},
    {"DECISION", "Hold Back: ID", "Up: note", "Down: Ask", "Dev   06:21"},
    {"DECISION", "Check sources", "on the phone", "before sharing.", "Maya   12:08"},
    {"QUESTION", "What will Ask", "cost in battery", "life?", "Dev   17:40"},
    {"ACTION", "Maya to test", "Time 2 vs 2 Duo", "No date set.", "Maya   21:21"}
};

FuzzyTime fuzzy_time(uint8_t hour, uint8_t minute) {
    static const char *const hours[] = {
        "twelve", "one", "two", "three", "four", "five", "six",
        "seven", "eight", "nine", "ten", "eleven"
    };
    static const char *const words[][2] = {
        {"", ""}, {"five", "past"}, {"ten", "past"}, {"quarter", "past"},
        {"twenty", "past"}, {"twenty", "five past"}, {"half", "past"},
        {"twenty", "five to"}, {"twenty", "to"}, {"quarter", "to"},
        {"ten", "to"}, {"getting", "on for"}, {"", ""}
    };
    const int step = (minute + 2) / 5;
    return (FuzzyTime){words[step][0], words[step][1], hours[(hour + (step > 6)) % 12]};
}

void ui_home(LifeUi *ui) {
    ui->screen = NOW;
    ui->cursor = 0;
    ui->armed = false;
}

static void open_ask(LifeUi *ui) {
    bool busy = ui->progress == WAITING || ui->progress == QUEUED ||
                ui->progress == UNKNOWN || ui->progress == STORAGE_ERROR;
    ui->screen = busy ? DOING : ASK;
    ui->armed = !busy && ui->linked;
}

Effect ui_press(LifeUi *ui, Key key, bool held) {
    if (ui->screen == CAPTURE) {
        if (key == BACK) {
            if (ui->capture == CAP_LINKING || ui->capture == CAP_ARMING || ui->capture == CAP_STARTING ||
                ui->capture == CAP_RECORDING || ui->capture == CAP_CONFIRM) {
                return DISCARD_RECORDING;
            }
            ui_home(ui);
        } else if (!held && key == MIDDLE) {
            if (ui->capture == CAP_RECORDING || ui->capture == CAP_CONFIRM)
                return FINISH_RECORDING;
            if (ui->capture != CAP_LINKING && ui->capture != CAP_ARMING && ui->capture != CAP_STARTING)
                ui_home(ui);
        }
        return REDRAW;
    }
    if (held) {
        if (ui->screen == NOW) {
            if ((key == UP || key == DOWN) && ui->voice_link) {
                ui->screen = CAPTURE;
                return key == UP ? START_NOTE : START_ASK;
            }
            if (key == DOWN) open_ask(ui);
            if (key == BACK) ui->screen = MUSIC_INFO;
            if (key == UP) ui->screen = RECORD_INFO;
        }
        return REDRAW;
    }
    if (ui->screen == NOW) {
        if (key == BACK) ui->screen = EXACT;
        if (key == UP) ui->screen = UP_NEXT;
        if (key == MIDDLE) ui->screen = MENU;
        if (key == DOWN) ui->screen = ui->capture == CAP_IDLE ? DOING : CAPTURE;
    } else if (key == BACK) {
        if (ui->screen == EXACT) return EXIT_APP;
        ui_home(ui);
    } else if ((ui->screen == MENU || ui->screen == PREVIEW) && key != MIDDLE) {
        const int count = ui->screen == MENU ? MENU_COUNT : SLIDE_COUNT;
        ui->cursor = (ui->cursor + (key == UP ? count - 1 : 1)) % count;
    } else if (key == MIDDLE) {
        switch (ui->screen) {
            case MENU:
                switch (ui->cursor) {
                    case 0:
                        if (ui->voice_link) ui->screen = ASK_INFO;
                        else open_ask(ui);
                        break;
                    case 1: ui->screen = UP_NEXT; break;
                    case 2: ui->screen = ui->capture == CAP_IDLE ? DOING : CAPTURE; break;
                    case 3: ui->screen = PREVIEW; break;
                    case 4: return EXIT_APP;
                }
                ui->cursor = 0;
                break;
            case UP_NEXT: open_ask(ui); break;
            case DOING:
                if (ui->voice_link) ui_home(ui);
                else if (ui->progress == READY) ui->screen = PREVIEW;
                else if (ui->progress == IDLE || (ui->progress == RETRY && ui->linked))
                    open_ask(ui);
                else ui_home(ui);
                break;
            case ASK:
                if (ui->armed && ui->linked) {
                    ui->screen = DOING;
                    ui->armed = false;
                    return SEND_DEMO;
                }
                ui->screen = PREVIEW;
                break;
            default: ui_home(ui); break;
        }
    }
    return REDRAW;
}
