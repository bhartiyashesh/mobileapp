"""Generate C constants from the independent v1 fixtures at test time."""
import json
from pathlib import Path


def literal(blob):
    return "".join(f"\\x{x:02x}" for x in blob)


data = json.loads(Path(__file__).with_name("wire-v1.json").read_text(encoding="utf-8"))
assert [v["type"] for v in data] == list(range(1, 9))
for v in data:
    print(f'static const TestFrame parts_{v["type"]}[] = {{')
    for hx in v["framesHex"]:
        raw = bytes.fromhex(hx)
        print('    {(const uint8_t *)"%s", %d},' % (literal(raw), len(raw)))
    print("};")
print("static const TestVector vectors[] = {")
for v in data:
    body = json.dumps(v["body"], separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    print('    {%d, %d, %d, %d, "%s", parts_%d, %d},' % (
        v["type"], v["session"], v["seq"], v["limit"], literal(body),
        v["type"], len(v["framesHex"]),
    ))
print("};")
