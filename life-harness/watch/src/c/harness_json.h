#ifndef LIFE_HARNESS_JSON_H
#define LIFE_HARNESS_JSON_H
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* Internal length-delimited validation for the wire codec. */
bool lh_json_valid(const char *json, size_t len, uint8_t type);

#endif
