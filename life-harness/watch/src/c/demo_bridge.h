#ifndef DEMO_BRIDGE_H
#define DEMO_BRIDGE_H

#include "life_ui.h"

void bridge_open(LifeUi *ui, void (*refresh)(void));
void bridge_submit(void);
void bridge_close(void);

#endif
