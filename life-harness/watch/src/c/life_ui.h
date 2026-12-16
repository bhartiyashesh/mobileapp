#ifndef LIFE_UI_H
#define LIFE_UI_H

#include <stdbool.h>
#include <stdint.h>

typedef enum {
    NOW, EXACT, MENU, UP_NEXT, ASK, DOING, PREVIEW, RECORD_INFO, MUSIC_INFO
} Screen;
typedef enum { BACK, UP, MIDDLE, DOWN } Key;
typedef enum { REDRAW, EXIT_APP, SEND_DEMO } Effect;
typedef enum {
    IDLE, WAITING, QUEUED, READY, REVIEW, STORAGE_ERROR, RETRY, UNKNOWN, REJECTED
} Progress;

typedef struct {
    Screen screen;
    Progress progress;
    uint8_t cursor;
    bool linked;
    bool armed;  // A local Preview button must never turn into Send under a finger.
} LifeUi;

typedef struct {
    const char *first, *second, *hour;
} FuzzyTime;

enum { MENU_COUNT = 5, SLIDE_COUNT = 6 };
extern const char *const menu_labels[MENU_COUNT];

typedef struct {
    const char *kind, *line1, *line2, *line3, *citation;
} Slide;
extern const Slide slides[SLIDE_COUNT];

FuzzyTime fuzzy_time(uint8_t hour, uint8_t minute);
void ui_home(LifeUi *ui);
Effect ui_press(LifeUi *ui, Key key, bool held);

#endif
