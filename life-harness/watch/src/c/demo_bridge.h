#ifndef DEMO_BRIDGE_H
#define DEMO_BRIDGE_H

#include "life_ui.h"

void bridge_open(LifeUi *ui, void (*refresh)(void));
void bridge_quick_launch(void);
void bridge_submit(void);
void bridge_record(bool ask);
void bridge_finish(void);
void bridge_discard(void);
unsigned bridge_seconds_left(void);
void bridge_close(void);

#endif
