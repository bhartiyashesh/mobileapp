"""Exercise the matching Life Harness firmware and PBW with an emulated phone."""

import argparse
import hashlib
import json
import queue
import shutil
import socket
import struct
import subprocess
import time
import uuid
import zlib
from contextlib import ExitStack
from pathlib import Path

from libpebble2.communication import PebbleConnection
from libpebble2.communication.transports.qemu import MessageTargetQemu
from libpebble2.communication.transports.qemu.protocol import QemuButton
from libpebble2.protocol.apps import AppRunState, AppRunStateStart
from libpebble2.protocol.system import SetUTC, TimeMessage
from libpebble2.services.appmessage import AppMessageService, ByteArray
from libpebble2.services.install import AppInstaller
from pbl import emulator
from pbl.build import BuildDir
from pbl.runners.core import RunnerConfig
from pbl.runners.qemu import SPI_FLASH_IMAGE, QemuRunner
from pblconsole.protocol import ConsoleTransport

APP = uuid.UUID("49b98d22-b8cf-47e9-89e4-069b72cbc715")
FACE = uuid.UUID("6fa25abd-6be0-49da-a4b8-ee2a17879d2a")
SETTINGS = uuid.UUID("07e0d9cb-8957-4bf7-9d42-35bf47caadfe")
FRAME = struct.Struct("<BBIIHHHI")
HELLO, REQUEST, RECEIPT, STATUS, CANCEL = 1, 2, 3, 4, 7
HOST = "127.0.0.1"


def digest(path):
    with open(path, "rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


class Phone(PebbleConnection):
    """Use the real AppMessage service and emulate the companion's voice profile."""

    def __init__(self, port):
        super().__init__(ConsoleTransport(f"socket://{HOST}:{port}"))
        self.buffer = b""
        self.voice = queue.Queue()
        self.audio = queue.Queue()
        self.acks = queue.Queue()
        self.inbox = queue.Queue()
        self.app = None
        self.sid = 80
        self.events = []
        self.connect()
        self.run_async()
        emulator.identify_as_phone(self)
        self.am = AppMessageService(self)
        self.am.register_handler(
            "ack", lambda tid, uid: self.acks.put((tid, uid, True))
        )
        self.am.register_handler(
            "nack", lambda tid, uid: self.acks.put((tid, uid, False))
        )
        self.am.register_handler("appmessage", self.receive)

    def receive(self, tid, uid, data):
        if uid == APP:
            self.inbox.put(data[1])

    def _handle_watch_message(self, message):
        # libpebble2 predates the AudioStream subtype. Decode just these endpoints
        # before the library parser, preserving fragment boundaries for the rest.
        self.buffer += message
        while len(self.buffer) >= 4:
            size, endpoint = struct.unpack_from(">HH", self.buffer)
            if len(self.buffer) < size + 4:
                break
            pkt, self.buffer = self.buffer[: size + 4], self.buffer[size + 4 :]
            if endpoint == 11000:
                self.voice.put(pkt[4:])
            elif endpoint == 10000:
                self.audio.put(pkt[4:])
            else:
                if endpoint == 52 and size == 17:
                    self.app = uuid.UUID(bytes=pkt[5:]) if pkt[4] == 1 else None
                super()._handle_watch_message(pkt)

    def expect(self, uid):
        deadline = time.monotonic() + 2
        while self.app != uid and time.monotonic() < deadline:
            time.sleep(0.025)
        assert self.app == uid, f"Expected foreground {uid}, got {self.app}"

    def log(self, event, **details):
        self.events.append({"event": event, **details})
        print(event, details, flush=True)

    def send(self, kind, **data):
        self.out_seq += 1
        raw = json.dumps(data, separators=(",", ":")).encode()
        stride = 12 if kind == HELLO else 76
        count = (len(raw) + stride - 1) // stride
        for i in range(count):
            frame = FRAME.pack(
                1, kind, self.sid, self.out_seq, i, count, len(raw), zlib.crc32(raw)
            )
            frame += raw[i * stride : (i + 1) * stride]
            tid = self.am.send_message(APP, {1: ByteArray(frame)})
            assert self.acks.get(timeout=2) == (tid, APP, True), "AppMessage rejected"

    def read(self, kind):
        self.in_seq += 1
        raw = b""
        index = 0
        while True:
            frame = self.inbox.get(timeout=2)
            ver, typ, sid, seq, pos, count, size, crc = FRAME.unpack_from(frame)
            assert (ver, typ, sid, seq, pos) == (1, kind, self.sid, self.in_seq, index)
            raw += frame[FRAME.size :]
            index += 1
            if index == count:
                break
        assert len(raw) == size and crc == zlib.crc32(raw)
        return json.loads(raw)

    def hello(self):
        self.expect(APP)
        self.sid += 1
        self.in_seq = self.out_seq = 0
        caps = {"limit": 96, "lastSeen": 0, "caps": ["voice-v1"]}
        self.send(HELLO, role="phone", **caps)
        assert self.read(HELLO) == dict(role="watch", **caps)

    def silent(self, label):
        time.sleep(0.4)
        assert self.inbox.empty() and self.voice.empty() and self.audio.empty(), label
        self.log(label)

    def start_audio(self, rid):
        self.send(STATUS, requestId=rid, state="armed")
        packet = self.voice.get(timeout=2)
        cmd, flags, subtype, session = struct.unpack_from("<BIBH", packet)
        assert (cmd, flags, subtype) == (1, 1, 4) and APP.bytes in packet
        reply = struct.pack("<BIBBH", 1, flags, 4, 0, session)
        self.send_raw(struct.pack(">HH", len(reply), 11000) + reply)
        return session

    def finish_audio(self, rid, session):
        assert self.read(REQUEST) == {"requestId": rid, "op": "finish"}
        frames = 0
        while True:
            packet = self.audio.get(timeout=2)
            typ, sid = struct.unpack_from("<BH", packet)
            assert sid == session
            if typ == 3:
                assert len(packet) == 3 and frames > 0
                break
            assert typ == 2
            offset = 4
            for _ in range(packet[3]):
                length = packet[offset]
                assert length > 0
                offset += 1 + length
                frames += 1
            assert offset == len(packet)
        self.send(RECEIPT, requestId=rid, state="queued", job=f"j{session}", event=1)
        self.log("simulated receipt", request=rid, frames=frames)


def exercise(pbw, phone, buttons, shot):
    def press(button, hold=False):
        buttons.send_packet(QemuButton(state=button), MessageTargetQemu())
        time.sleep(0.68 if hold else 0.08)
        buttons.send_packet(QemuButton(state=0), MessageTargetQemu())
        time.sleep(0.4)

    def exit_app(taps):
        for _ in range(taps):
            press(back)
        phone.expect(FACE)

    back, up, middle, down = 1, 2, 4, 8
    phone.expect(FACE)
    # Fixed UTC clock for comparable fuzzy-time screenshots.
    phone.send_packet(
        TimeMessage(message=SetUTC(unix_time=1797411300, utc_offset=0, tz_name="UTC"))
    )
    time.sleep(0.5)
    shot("boot")
    AppInstaller(phone, str(pbw)).install()
    phone.hello()
    phone.silent("ordinary launch stayed idle")
    shot("ordinary")
    exit_app(2)

    phone.send_packet(AppRunState(data=AppRunStateStart(uuid=SETTINGS)))
    phone.expect(SETTINGS)
    time.sleep(0.6)
    for _ in range(6):
        press(down)
    shot("settings")
    for name in ("voice_off", "confirm", "voice_on"):
        press(middle)
        shot(name)
    exit_app(2)

    for op, key, cancel in (
        ("note", up, True),
        ("ask", down, False),
        ("note", up, False),
    ):
        press(key, hold=True)
        phone.expect(APP)
        shot("cancel_link" if cancel else op + "_link")
        phone.hello()
        request = phone.read(REQUEST)
        rid = request["requestId"]
        assert request["op"] == op and rid.startswith(f"v-{phone.sid}-")
        phone.log("hold", operation=op, request=rid)
        if cancel:
            press(back)
            assert phone.read(CANCEL) == {"requestId": rid}
            phone.silent("Back discarded before mic startup")
            shot("cancelled")
        else:
            session = phone.start_audio(rid)
            time.sleep(0.75)
            shot(op + "_recording")
            press(middle)
            phone.finish_audio(rid, session)
            time.sleep(0.35)
            shot(op + "_saved")
        exit_app(3)

    press(down, hold=True)
    phone.expect(APP)
    shot("late_link")
    time.sleep(4.3)
    phone.hello()
    phone.silent("expired hold stayed idle")
    shot("late_after")
    exit_app(2)


def run(args):
    build = BuildDir(args.firmware, str(args.os_root))
    cfg = build.config
    if not (
        cfg.CONFIG_SOC_QEMU_PEBBLE
        and cfg.CONFIG_LIFE_HARNESS
        and cfg.CONFIG_PP_TRANSPORT_CONSOLE
    ):
        raise SystemExit("Expected a Life Harness QEMU firmware with console transport")
    if cfg.CONFIG_BT_HCI_UART:
        raise SystemExit("Tests require the emulated Bluetooth controller")
    out = args.out
    out.mkdir(parents=True, exist_ok=False)
    spi = out / SPI_FLASH_IMAGE
    shutil.copyfile(args.firmware / SPI_FLASH_IMAGE, spi)
    runner = QemuRunner(
        RunnerConfig(board_dir=str(args.os_root / "boards/qemu_pebble"), build=build)
    )
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(3)]
        for sock in sockets:
            sock.bind((HOST, 0))
        qmp, buttons, console = [sock.getsockname()[1] for sock in sockets]

    def listen(port):
        return f"tcp:{HOST}:{port},server=on,wait=off,nodelay=on"

    cmd = [
        str(args.qemu),
        "-display",
        "none",
        "-no-reboot",
        "-qmp",
        listen(qmp),
        "-serial",
        "null",
        "-serial",
        listen(buttons),
        "-serial",
        listen(console),
    ]
    cmd += runner._machine_args(build, SPI_FLASH_IMAGE, audio=False)
    report = {
        "board": build.board,
        "pbw": digest(args.pbw),
        "elf": digest(build.elf),
        "flash": digest(spi),
    }
    with (out / "qemu.log").open("wb") as log:
        proc = subprocess.Popen(
            cmd, cwd=out, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT
        )
        try:
            time.sleep(4)
            if proc.poll() is not None:
                raise RuntimeError(f"QEMU exited. Inspect {out / 'qemu.log'}")
            with (
                socket.create_connection((HOST, qmp), timeout=5) as sock,
                sock.makefile("rw") as stream,
            ):
                assert "QMP" in json.loads(stream.readline())

                def command(name, **params):
                    stream.write(
                        json.dumps({"execute": name, "arguments": params}) + "\n"
                    )
                    stream.flush()
                    while True:
                        reply = json.loads(stream.readline())
                        if "event" not in reply:
                            assert "return" in reply, reply
                            return

                def shot(name):
                    command("screendump", filename=name + ".png", format="png")

                command("qmp_capabilities")
                phone = Phone(console)
                report["events"] = phone.events
                exercise(args.pbw, phone, emulator.connect_emulator(port=buttons), shot)
                report["passed"] = True
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=4)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
            spi.unlink()
            (out / "report.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Run without -O to enable test assertions")
    parser = argparse.ArgumentParser(description=__doc__)
    for field in ("os-root", "firmware", "pbw", "out"):
        parser.add_argument("--" + field, required=True, type=Path)
    parser.add_argument("--qemu", type=Path, default=shutil.which("qemu-pebble"))
    args = parser.parse_args()
    if not args.qemu:
        parser.error("Specify --qemu or put qemu-pebble on PATH")
    for key, path in vars(args).items():
        setattr(args, key, Path(path).resolve())
    run(args)
