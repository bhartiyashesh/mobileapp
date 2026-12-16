/* Bounded JSON profile for Life Harness. No heap, recursion, or casting an
 * untrusted payload to a struct. Property names are plain ASCII tokens.
 * Values may contain UTF-8 or JSON escapes, but never an embedded NUL. */
#include "harness_json.h"
#include "harness_wire.h"

#include <string.h>

enum {
    MAX_DEPTH = 12, MAX_KEYS_ON_PATH = 48,
    MAX_FIELD_BYTES = 96, MAX_LABEL_BYTES = 64, MAX_COMMAND_BYTES = 256
};
typedef struct {
    const uint8_t *p, *end;
} Cursor;

static bool take(Cursor *s, uint8_t byte) {
    if (s->p == s->end || *s->p != byte) return false;
    s->p++;
    return true;
}

static void space(Cursor *s) {
    while (s->p < s->end &&
           (*s->p == ' ' || *s->p == '\n' || *s->p == '\r' || *s->p == '\t')) {
        s->p++;
    }
}

static bool hex4(Cursor *s, uint32_t *value) {
    *value = 0;
    for (unsigned i = 0; i < 4; ++i) {
        if (s->p == s->end) return false;
        const unsigned c = *s->p++;
        unsigned digit;
        if (c >= '0' && c <= '9') digit = c - '0';
        else if (c >= 'a' && c <= 'f') digit = c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') digit = c - 'A' + 10;
        else return false;
        *value = *value * 16u + digit;
    }
    return true;
}

/* Decode a scalar, checking for overlong forms and unpaired surrogates. */
static bool scalar(Cursor *s, uint32_t *code) {
    const uint8_t first = *s->p++;
    if (first < 0x20) return false;
    if (first == '\\') {
        if (s->p == s->end) return false;
        const uint8_t esc = *s->p++;
        switch (esc) {
            case '"': case '/': case '\\': *code = esc; return true;
            case 'n': *code = '\n'; return true;
            case 'r': *code = '\r'; return true;
            case 't': *code = '\t'; return true;
            case 'f': *code = '\f'; return true;
            case 'b': *code = '\b'; return true;
            case 'u': break;
            default: return false;
        }
        if (!hex4(s, code) || !*code) return false;
        if (*code >= 0xd800 && *code <= 0xdbff) {
            uint32_t low;
            if (!take(s, '\\') || !take(s, 'u') || !hex4(s, &low) ||
                low < 0xdc00 || low > 0xdfff) return false;
            *code = 0x10000u + ((*code - 0xd800u) << 10) + low - 0xdc00u;
        }
        return *code < 0xd800 || *code > 0xdfff;
    }
    if (first < 0x80) {
        *code = first;
        return true;
    }
    if (first < 0xc2 || first > 0xf4) return false;
    const unsigned n = first < 0xe0 ? 1u : first < 0xf0 ? 2u : 3u;
    *code = first & (0x3fu >> n);
    for (unsigned i = 0; i < n; ++i) {
        if (s->p == s->end || (*s->p & 0xc0) != 0x80) return false;
        *code = (*code << 6) | (*s->p++ & 0x3fu);
    }
    return !(n == 2 && *code < 0x800) && !(n == 3 && *code < 0x10000) &&
           *code <= 0x10ffff && (*code < 0xd800 || *code > 0xdfff);
}

/* Capacity includes space for a NUL terminator even in validation-only mode. */
static bool read_string(Cursor *s, char *out, size_t capacity) {
    if (!take(s, '"')) return false;
    size_t pos = 0;
    while (s->p < s->end) {
        if (take(s, '"')) {
            if (out) out[pos] = '\0';
            return true;
        }
        uint32_t cp;
        if (!scalar(s, &cp)) return false;
        const unsigned n = cp < 0x80 ? 1u : cp < 0x800 ? 2u : cp < 0x10000 ? 3u : 4u;
        if (pos + n >= capacity) return false;
        if (!out) {
            pos += n;
            continue;
        }
        for (unsigned i = n - 1; i > 0; --i) {
            out[pos + i] = (char)(0x80u | (cp & 0x3fu));
            cp >>= 6;
        }
        const uint8_t prefix[] = {0, 0, 0xc0, 0xe0, 0xf0};
        out[pos] = (char)(prefix[n] | cp);
        pos += n;
    }
    return false;
}

static bool digits(Cursor *s) {
    const uint8_t *start = s->p;
    while (s->p < s->end && *s->p >= '0' && *s->p <= '9') s->p++;
    return s->p != start;
}

static bool read_value(Cursor *s, size_t max_bytes) {
    if (s->p == s->end) return false;
    const char *word = NULL;
    switch (*s->p) {
        case '"': return read_string(s, NULL, max_bytes + 1);
        case 'n': word = "null"; break;
        case 't': word = "true"; break;
        case 'f': word = "false"; break;
        default:
            take(s, '-');
            if (!take(s, '0') && !digits(s)) return false;
            if (take(s, '.') && !digits(s)) return false;
            if (take(s, 'e') || take(s, 'E')) {
                if (!take(s, '+')) take(s, '-');
                if (!digits(s)) return false;
            }
            return true;
    }
    while (*word) if (!take(s, (uint8_t)*word++)) return false;
    return true;
}

typedef struct {
    uint8_t close, first_key;
    bool empty;
} Container;

typedef struct {
    uint16_t start;
    uint8_t size;
} Key;

static bool name_byte(uint8_t c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
           (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
}

/* Validate the entire document even when a requested key occurs first. */
static bool scan(const char *json, size_t len, uint8_t type, const char *key, Cursor *hit) {
    if (!json || !len || len > LH_PAYLOAD_MAX) return false;
    const uint8_t *base = (const uint8_t *)json;
    Cursor s = { base, base + len };
    space(&s);
    if (!take(&s, '{')) return false;
    Container stack[MAX_DEPTH] = { { '}', 0, true } };
    Key keys[MAX_KEYS_ON_PATH];
    unsigned depth = 1;
    uint8_t used = 0;
    const size_t wanted = key ? strlen(key) : 0;
    bool found = false;
    while (depth) {
        Container *here = &stack[depth - 1];
        space(&s);
        if (take(&s, here->close)) {
            used = here->first_key;
            --depth;
            continue;
        }
        if (!here->empty && !take(&s, ',')) return false;
        here->empty = false;
        space(&s);
        size_t max_bytes = MAX_FIELD_BYTES;
        if (here->close == '}') {
            if (!take(&s, '"') || used >= MAX_KEYS_ON_PATH) return false;
            const uint8_t *start = s.p;
            while (s.p < s.end && name_byte(*s.p)) s.p++;
            const size_t size = (size_t)(s.p - start);
            if (!size || size > MAX_FIELD_BYTES || !take(&s, '"')) return false;
            for (unsigned i = here->first_key; i < used; ++i) {
                if (keys[i].size == size && !memcmp(base + keys[i].start, start, size)) {
                    return false;
                }
            }
            keys[used++] = (Key){ (uint16_t)(start - base), (uint8_t)size };
            if (size == 5 && !memcmp(start, "label", 5)) max_bytes = MAX_LABEL_BYTES;
            if (type == LH_REQUEST && depth == 1 && size == 7 &&
                !memcmp(start, "command", 7)) max_bytes = MAX_COMMAND_BYTES;
            space(&s);
            if (!take(&s, ':')) return false;
            space(&s);
            if (depth == 1 && key && size == wanted && !memcmp(key, start, size)) {
                *hit = s;
                found = true;
            }
        }
        if (s.p == s.end) return false;
        if (*s.p == '[' || *s.p == '{') {
            if (depth == MAX_DEPTH) return false;
            const uint8_t close = (uint8_t)(*s.p++ == '[' ? ']' : '}');
            stack[depth++] = (Container){ close, used, true };
        } else if (!read_value(&s, max_bytes)) {
            return false;
        }
    }
    space(&s);
    return s.p == s.end && (!key || found);
}

bool lh_json_valid(const char *json, size_t len, uint8_t type) {
    return scan(json, len, type, NULL, NULL);
}

static bool lookup(const char *json, const char *key, Cursor *hit) {
    if (!json || !key) return false;
    size_t len = 0;
    while (len <= LH_PAYLOAD_MAX && json[len]) ++len;
    /* Accessors also support the longer REQUEST command. The codec has
     * already validated the message against its actual type. */
    return scan(json, len, LH_REQUEST, key, hit);
}

bool lh_json_u32(const char *json, const char *key, uint32_t *out) {
    Cursor s;
    if (!out || !lookup(json, key, &s) || *s.p < '0' || *s.p > '9') return false;
    uint32_t value = 0;
    do {
        const uint32_t digit = (uint32_t)(*s.p++ - '0');
        if (value > (UINT32_MAX - digit) / 10u) return false;
        value = value * 10u + digit;
    } while (s.p < s.end && *s.p >= '0' && *s.p <= '9');
    if (s.p < s.end && (*s.p == 'e' || *s.p == 'E' || *s.p == '.')) return false;
    *out = value;
    return true;
}

bool lh_json_text(const char *json, const char *key, char *out, size_t capacity) {
    Cursor s;
    if (!out || !capacity) return false;
    if (!lookup(json, key, &s) || !read_string(&s, out, capacity)) {
        out[0] = '\0';
        return false;
    }
    return true;
}

bool lh_json_is(const char *json, const char *key, const char *value) {
    char text[MAX_FIELD_BYTES + 1];
    return value && lh_json_text(json, key, text, sizeof(text)) && !strcmp(text, value);
}

bool lh_json_has_cap(const char *json, const char *value) {
    Cursor s;
    if (!value || !lookup(json, "caps", &s) || !take(&s, '[')) return false;
    bool found = false;
    do {
        space(&s);
        char text[MAX_FIELD_BYTES + 1];
        if (!read_string(&s, text, sizeof(text))) return false;
        if (!strcmp(text, value)) found = true;
        space(&s);
    } while (take(&s, ','));
    return found && take(&s, ']');
}
