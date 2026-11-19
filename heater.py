#!/usr/bin/env python3
"""BLE client for the "Air Heater" (neo.apk). See heater-protocol.md.

Requires: pip install bleak

Usage:
    heater.py [-a ADDR] set [--mode 1|2] [--temp N]   # change run type / set value
    heater.py [-a ADDR] level --level 1-10            # manual-mode level (fan verified for levels 3-10; level 1 value 8 is rejected)
    heater.py scan
    heater.py [-a ADDR] [-p PASSWORD] info      # board info + config
    heater.py [-a ADDR] [-p PASSWORD] status    # one run-state reading
    heater.py [-a ADDR] [-p PASSWORD] monitor   # continuous run-state
    heater.py [-a ADDR] [-p PASSWORD] on|off

Without -a the first device named "Air Heater" is used.
Tested against one real heater; see the Status note in heater-protocol.md for what
is verified (requests, poll, on/off, 0x51, 0xA5/0x5D/0x5A responses) and what is not
(0x5C config read, config write, units/voice, timer).
"""
import argparse
import asyncio
import struct
import time
from datetime import datetime

from bleak import BleakClient, BleakScanner

DEVICE_NAME = "Air Heater"
SVC = "0000fff0-0000-1000-8000-00805f9b34fb"
FFF1 = "0000fff1-0000-1000-8000-00805f9b34fb"
FFF2 = "0000fff2-0000-1000-8000-00805f9b34fb"

CMD_ON, CMD_OFF, CMD_SET = 0x5A, 0x5C, 0x51  # 0x51: change run type / set value


# ---------------------------------------------------------------- framing
def crc16_modbus(data: bytes) -> int:
    crc = 0xFFFF
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0xA001 if crc & 1 else crc >> 1
    return crc


def with_crc(body: bytes) -> bytes:
    # The app sends the CRC high byte first (reverse of standard Modbus).
    return body + struct.pack(">H", crc16_modbus(body))


def timestamp() -> int:
    off = datetime.now().astimezone().utcoffset().total_seconds()
    return int(time.time() + off) & 0xFFFFFFFF


def req_board_info(password: int = 0) -> bytes:
    return with_crc(bytes([0x29, 0x0D, 0x5D, 0x00])
                    + struct.pack(">II", timestamp(), password) + b"\x01")


def req_config(password: int = 0) -> bytes:
    # Same layout as board info but type 0x5C (WindMachineActivity.readConfigData).
    return with_crc(bytes([0x29, 0x0D, 0x5C, 0x00])
                    + struct.pack(">II", timestamp(), password) + b"\x01")


def req_set_data() -> bytes:
    return with_crc(bytes([0x29, 0x0D, 0xFF, 0x00])
                    + struct.pack(">I", timestamp()) + b"\x00" * 4 + b"\x01")


def req_control(cmd: int, run_type: int, set_temp: int, altitude: int) -> bytes:
    return with_crc(bytes([0xA5, 0x09, 0x01, cmd, run_type, set_temp])
                    + struct.pack(">H", altitude) + b"\x01")


def req_poll(run_type: int, set_temp: int, altitude: int) -> bytes:
    """Control frame with cmd 0: the app sends this every 3 s and the heater
    answers with the 0x5A run-state frame (WindMachineActivity.initReadRunDataTimer)."""
    return req_control(0x00, run_type, set_temp, altitude)


# ---------------------------------------------------------------- parsing
def u(b, off, n=1):
    return int.from_bytes(b[off:off + n], "big")


def s(b, off, n=2):
    return int.from_bytes(b[off:off + n], "big", signed=True)


def parse(frame: bytes) -> dict:
    t = frame[0]
    if t == 0x5A:
        d = dict(type="run_state", run_state=u(frame, 3), warn_state=u(frame, 4),
                 supply_voltage=u(frame, 5, 2), fan_speed=u(frame, 7, 2),
                 electric_voltage=u(frame, 9, 2), igniter_voltage=u(frame, 11, 2),
                 igniter_current=u(frame, 13, 2), set_temp=u(frame, 15),
                 pump_hz=u(frame, 16), residual_oil=u(frame, 17),
                 flame_temp=s(frame, 18), hot_water_temp=s(frame, 20),
                 water_temp=s(frame, 22), pump_current=u(frame, 24, 2),
                 residual_work_time=u(frame, 26), on_off=u(frame, 27))
        if len(frame) >= 36:
            d.update(altitude=u(frame, 32, 2), run_type=u(frame, 34),
                     room_temp=s(frame, 35, 1))
        if d["warn_state"] > 1:  # app subtracts 1
            d["warn_state"] -= 1
        return d
    if t == 0x5C:
        return dict(type="config", device_type=u(frame, 2), oil_type=u(frame, 3),
                    heat_reset_t=u(frame, 4), heat_stop_t=u(frame, 5),
                    min_oil=u(frame, 6), max_oil=u(frame, 7),
                    min_fan=u(frame, 8, 2), max_fan=u(frame, 10, 2),
                    igt_plug_power=u(frame, 12), work_mode=u(frame, 13),
                    auto_start=u(frame, 14), oil_capacity=u(frame, 15),
                    oil_flow=u(frame, 16), password=u(frame, 17, 4))
    if t == 0x5D:
        return dict(type="board_info", serial=frame[3:11].hex().upper(),
                    run_time=u(frame, 11, 4), ignitions=u(frame, 15, 2),
                    temp_unit=u(frame, 17), altitude_unit=u(frame, 18),
                    language=u(frame, 19), voice=u(frame, 20))
    if t == 0xA5:
        return dict(type="set_data", run_cmd=u(frame, 3), run_type=u(frame, 4),
                    set_temp=u(frame, 5), altitude=u(frame, 6, 2))
    return dict(type=f"unknown_0x{t:02X}", raw=frame.hex())


# ---------------------------------------------------------------- client
class Heater:
    def __init__(self, client: BleakClient):
        self.c = client
        self.buf = b""
        self.q: asyncio.Queue = asyncio.Queue()
        self.write_uuid = FFF2

    def _on_notify(self, _h, data: bytearray):
        self.buf += bytes(data)
        # complete when len byte == total - 2; resync once on mismatch
        while len(self.buf) >= 2:
            if self.buf[1] == len(self.buf) - 2:
                self.q.put_nowait(self.buf)
                self.buf = b""
            elif self.buf[1] < len(self.buf) - 2:
                self.buf = bytes(data)  # stale data: restart with this chunk
                break
            else:
                break

    async def start(self):
        # Tries notify on FFF1 first; the heater only supports notify on FFF2 (the
        # "new" layout: notify FFF2 / write FFF1), so start_notify(FFF1) fails and the
        # loop falls through to it.
        for notify, write in ((FFF1, FFF2), (FFF2, FFF1)):
            try:
                await self.c.start_notify(notify, self._on_notify)
                self.write_uuid = write
                return
            except Exception:
                continue
        raise RuntimeError("could not enable notifications on FFF1 or FFF2")

    async def send(self, frame: bytes):
        for i in range(0, len(frame), 20):
            await self.c.write_gatt_char(self.write_uuid, frame[i:i + 20],
                                         response=False)  # the app uses write-without-response (ATT Write Command)
            await asyncio.sleep(0.1)

    async def request(self, frame: bytes, want: int, timeout=5.0) -> dict:
        while not self.q.empty():
            self.q.get_nowait()
        await self.send(frame)
        end = time.monotonic() + timeout
        while (left := end - time.monotonic()) > 0:
            raw = await asyncio.wait_for(self.q.get(), left)
            if raw[0] == want:
                return parse(raw)
        raise TimeoutError(f"no 0x{want:02X} response")

    async def frames(self):
        while True:
            yield parse(await self.q.get())


async def find(addr):
    if addr:
        return addr
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: (d.name or ad.local_name) == DEVICE_NAME, timeout=10)
    if not dev:
        raise SystemExit(f'no device named "{DEVICE_NAME}" found')
    return dev


def show(d: dict):
    print(d["type"])
    for k, v in d.items():
        if k != "type":
            print(f"  {k:20} {v}")


async def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawTextHelpFormatter)
    ap.add_argument("command", choices=["scan", "info", "status", "monitor",
                                        "on", "off", "set", "level"])
    ap.add_argument("-a", "--address")
    ap.add_argument("-p", "--password", type=int, default=0)
    ap.add_argument("--mode", type=int, choices=[1, 2],
                    help="set: run type (1 = manual control, 2 = automatic temperature control)")
    ap.add_argument("--temp", type=int, help="set: set temperature / level value")
    ap.add_argument("--level", type=int, choices=range(1, 11), metavar="1-10",
                    help="level: manual-mode level; sent as run type 1 with value 8 + 3*(n-1)")
    args = ap.parse_args()

    if args.command == "scan":
        for d in await BleakScanner.discover(timeout=8):
            print(d.address, d.name)
        return

    async with BleakClient(await find(args.address)) as client:
        h = Heater(client)
        await h.start()

        if args.command == "info":
            for name, frame, want in (
                    ("board info", req_board_info(args.password), 0x5D),
                    ("config", req_config(args.password), 0x5C),
                    ("set data", req_set_data(), 0xA5)):
                try:
                    show(await h.request(frame, want))
                except TimeoutError:
                    print(f"{name}: no reply")
        elif args.command in ("status", "monitor"):
            # Run state is only sent in answer to the poll (control, cmd 0) frame,
            # which carries the current runType/setTemp/altitude.
            cur = await h.request(req_set_data(), 0xA5)
            poll = req_poll(cur["run_type"], cur["set_temp"], cur["altitude"])
            while True:
                try:
                    d = await h.request(poll, 0x5A, timeout=3)
                    if args.command == "status":
                        show(d)
                        break
                    print(datetime.now().strftime("%H:%M:%S"), d)
                except TimeoutError:
                    print("no run-state reply")
                    if args.command == "status":
                        break
                await asyncio.sleep(2)
        elif args.command == "level":
            if args.level is None:
                raise SystemExit("level needs --level 1-10")
            cur = await h.request(req_set_data(), 0xA5)
            temp = 8 + 3 * (args.level - 1)
            await h.send(req_control(CMD_SET, 1, temp, cur["altitude"]))
            print(f"sent level {args.level} (run_type=1 temp={temp})")
        elif args.command == "set":
            cur = await h.request(req_set_data(), 0xA5)
            run_type = args.mode or cur["run_type"] or 1
            temp = cur["set_temp"] if args.temp is None else args.temp
            await h.send(req_control(CMD_SET, run_type, temp, cur["altitude"]))
            print(f"sent set: run_type={run_type} temp={temp}")
        else:
            # Reuse current runType/setTemp/altitude from the heater.
            cur = await h.request(req_set_data(), 0xA5)
            run_type = cur["run_type"] or 1
            cmd = CMD_ON if args.command == "on" else CMD_OFF
            await h.send(req_control(cmd, run_type, cur["set_temp"],
                                     cur["altitude"]))
            print(f"sent {args.command}")


if __name__ == "__main__":
    asyncio.run(main())
