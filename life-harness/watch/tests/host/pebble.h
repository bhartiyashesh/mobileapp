// Minimal callbacks for exercising the bridge on a host. These are test doubles,
// not SDK declarations or evidence that a PBW compiles or runs on hardware.
#ifndef HOST_PEBBLE_H
#define HOST_PEBBLE_H
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <string.h>
#include <stdio.h>
#include <time.h>

enum { APP_MSG_OK = 0, DICT_OK = 0, TUPLE_BYTE_ARRAY = 0 };
typedef enum { BUTTON_ID_BACK, BUTTON_ID_UP, BUTTON_ID_SELECT, BUTTON_ID_DOWN } ButtonId;
typedef enum {
    APP_LAUNCH_SYSTEM, APP_LAUNCH_USER, APP_LAUNCH_PHONE, APP_LAUNCH_WAKEUP,
    APP_LAUNCH_WORKER, APP_LAUNCH_QUICK_LAUNCH, APP_LAUNCH_TIMELINE_ACTION,
    APP_LAUNCH_SMARTSTRAP
} AppLaunchReason;
typedef enum {
    APP_QUICK_LAUNCH_ACTION_NONE, APP_QUICK_LAUNCH_ACTION_HOLD, APP_QUICK_LAUNCH_ACTION_TAP,
    APP_QUICK_LAUNCH_ACTION_COMBO
} AppQuickLaunchAction;
AppLaunchReason launch_reason(void);
ButtonId launch_button(void);
AppQuickLaunchAction launch_get_quick_launch_action(void);
typedef int AppMessageResult;
typedef struct { uint8_t data[96]; } Value;
typedef struct { int key, type; uint16_t length; Value *value; } Tuple;
typedef struct { Tuple *item; } DictionaryIterator;
typedef struct { void (*pebble_app_connection_handler)(bool); } ConnectionHandlers;
typedef struct { void (*fire)(void *); } AppTimer;
typedef void (*AppMessageCallback)(DictionaryIterator *, void *);
typedef void (*FailedCallback)(DictionaryIterator *, AppMessageResult, void *);

void app_message_register_inbox_received(AppMessageCallback f);
void app_message_register_outbox_sent(AppMessageCallback f);
void app_message_register_outbox_failed(FailedCallback f);
void app_message_deregister_callbacks(void);
int app_message_open(uint32_t in, uint32_t out);
int app_message_outbox_begin(DictionaryIterator **out);
int app_message_outbox_send(void);
Tuple *dict_read_first(DictionaryIterator *in);
Tuple *dict_read_next(DictionaryIterator *in);
int dict_write_data(DictionaryIterator *out, uint32_t key, const uint8_t *bytes, uint16_t size);
void connection_service_subscribe(ConnectionHandlers handlers);
bool connection_service_peek_pebble_app_connection(void);
void connection_service_unsubscribe(void);
bool persist_exists(uint32_t key);
int32_t persist_read_int(uint32_t key);
int persist_write_int(uint32_t key, int32_t value);
AppTimer *app_timer_register(uint32_t timeout, void (*cb)(void *), void *ctx);
void app_timer_cancel(AppTimer *timer);
uint16_t time_ms(time_t *seconds, uint16_t *ms);
int persist_read_data(uint32_t key, void *data, size_t capacity);
int persist_write_data(uint32_t key, const void *data, size_t size);
typedef enum {
    MicStreamStartOk, MicStreamStartErrBusy, MicStreamStartErrNotForeground,
    MicStreamStartErrInvalidArgs, MicStreamStartErrNoMemory, MicStreamStartErrWatchface,
    MicStreamStartErrUnavailable
} MicStreamStartResult;
typedef enum {
    MicStreamStopReasonStopped, MicStreamStopReasonFocusLost, MicStreamStopReasonInterrupted,
    MicStreamStopReasonPhone, MicStreamStopReasonError
} MicStreamStopReason;
typedef struct {
    void (*started)(void *);
    void (*stopped)(MicStreamStopReason, void *);
} MicStreamHandlers;
MicStreamStartResult mic_stream_to_phone_start(MicStreamHandlers handlers, void *context);
void mic_stream_to_phone_stop(void);
#endif
