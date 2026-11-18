# Air Heater BLE Protocol

Reverse-engineered from `neo.apk` (package `com.hc.neo`) by static analysis of the
Dalvik bytecode (`BleHelper`, `BlueSearchActivity`, `WindMachineActivity`,
`WindMachineConfigActivity`, `DataConvertUtil`, `BleConstant`).

> **Status:** tested against one real heater (Nov 2026). Verified there: requests 3.1,
> 3.2, the poll, on, off and `0x51`; the `0xA5`, `0x5D` and `0x5A` responses; the CRC
> (high byte first, for requests and responses); the "new" notify/write layout. A
> second source was an HCI snoop capture of the vendor app. Not verified: the `0x5C`
> config read (never answered), the config write (3.5), units/voice (3.4), timer
> frames. Other offsets and field orders come from reading bytecode. Items marked *(uncertain)*
> are the weakest.

## 1. Transport

The heater is a Bluetooth Low Energy (GATT) peripheral. There is no Wi-Fi, TCP or
MQTT link between the app and the heater.

| Item | Value |
|---|---|
| Advertised name | `Air Heater` (the app filters scan results on it) |
| Service | `0000FFF0-0000-1000-8000-00805F9B34FB` |
| Characteristic `FFF1` | `0000FFF1-0000-1000-8000-00805F9B34FB` |
| Characteristic `FFF2` | `0000FFF2-0000-1000-8000-00805F9B34FB` |

Two layouts exist for different firmware generations:

| Layout | Notify on | Write on |
|---|---|---|
| "Old" | `FFF1` | `FFF2` |
| "New" (tried first by the vendor app) | `FFF2` | `FFF1` |

The vendor app actually enables notifications on `FFF2` first (after requesting
MTU 200 and waiting 1 s) and only falls back to the old layout. The test heater has
`FFF2` = NOTIFY (with CCCD) and `FFF1` = WRITE/WRITE_NR, i.e. the "new" layout.
The app writes with ATT Write Command (write without response) to `FFF1`, confirmed by an HCI snoop capture.

### Writing

An HCI snoop capture of the vendor app shows it writes with **ATT Write Command**
(write without response) to `FFF1`, after requesting MTU 498 (the heater answers
247) and writing `0100` to the `FFF2` CCCD. Both clients here do the same.

- Frames longer than the MTU are split into MTU-sized chunks, with a 100 ms pause
  between chunks.
- The write type is chosen by `BleHelper.sendCommand` (`WRITE_TYPE_DEFAULT` or
  `NO_RESPONSE`, depending on a flag).

### Receiving

Notifications may arrive fragmented. The app appends each notification (as a hex
string) to a buffer and treats the frame as complete when:

```
len_byte == (total_bytes - 2)
```

where `len_byte` is byte 1 of the response. If the length does not match, the app
keeps the buffer and waits for more data. After two consecutive mismatches it
discards the buffer.

## 2. Common conventions

- **CRC:** CRC-16/Modbus (init `0xFFFF`, polynomial `0xA001`, reflected), computed
  over every request byte before the CRC. Transmitted **high byte first**, the
  reverse of standard Modbus.
- **Length byte (requests):** byte 1 is the number of bytes before the CRC
  (total frame length minus 2).
- **Integers:** multi-byte values are big-endian.
- **Timestamp:** a big-endian uint32 of `unix_time_seconds + local_utc_offset_seconds`.
- **Password:** a big-endian uint32, `0` if none is set. It is sent in the clear.
  The heater echoes its stored password in the `0x5C` response, and the app
  compares it with the user's input.

## 3. Requests (phone to heater)

`[crc:2]` is the CRC described above.

### 3.1 Read board info

```
29 0D 5D 00 [ts:4] [pw:4] 01 [crc:2]          (15 bytes)
```

Returns a `0x5D` response (serial number, run time, ignition count, settings). On the
test heater the reply was mostly zeros (serial `0000000000000000`, language `0xFF`),
so the board's stored values look uninitialised.

### 3.1b Read config (verified in `WindMachineActivity.readConfigData`)

```
29 0D 5C 00 [ts:4] [pw:4] 01 [crc:2]          (15 bytes)
```

Same layout as 3.1 with type `0x5C`; returns the `0x5C` config response. The old
version of this doc listed only 3.1 and 3.2. **The test heater never answers it.**
This was tried with password 0, with the password as ASCII `30303030`, repeated, and
after other requests, and the same 15-byte frame was captured from the vendor app in
an HCI snoop log: the app sent it once, got no notification and no disconnect, and
never sent anything else. So the vendor app itself cannot progress on this heater
(it waits on the `0x5C` reply to learn the device type and stored password). The
heater still answers 3.2, the poll and the control frames.

### 3.2 Read set/config data

```
29 0D FF 00 [ts:4] 00 00 00 00 01 [crc:2]     (15 bytes)
```

Returns the current set values as an `0xA5` response (verified on hardware).

### 3.3 Control (on / off / reset oil)

```
A5 09 01 [cmd] [runType] [setTemp] [alt:2] 01 [crc:2]     (11 bytes)
```

| Field | Meaning |
|---|---|
| `cmd` | `0x00` poll (see below), `0x5A` (90) turn on, `0x5C` (92) turn off, `0x51` (81) change run type / set value, `0x50` (80) reset oil counter |
| `runType` | `1` = manual control (`mul_control_t`, 手动控温), `2` = automatic temperature control (`auto_control_t`, 自动控温). The app defaults to `1` |
| `setTemp` | In automatic mode the target room temperature; in manual mode the app shows it as a level 1-10 (value 8 + 3 × (level − 1), i.e. 8..35). App default `8` |
| `alt` | Altitude, big-endian 16-bit |

**Poll (verified on hardware):** the app sends this same frame with `cmd = 0` every
3 s, filled with the last `runType`/`setTemp`/`altitude` it read from `0xA5`. The
heater answers with the `0x5A` run-state frame. `0x5A` is *only* sent in answer to this
poll, not to 3.1 or 3.2. Order the app uses: poll, then (1 s later) 3.1b, then (1 s
later) 3.1.

The app picks `0x5A` when the heater is stopped (`runState == 0`) and `0x5C`
otherwise (`WindMachineActivity.setOnOff`).

**Verified on hardware (test heater, Nov 2026):**

- `0x5A` starts the heater and `0x5C` stops it. The heater went through run
  states 1, 2, 4 and 5 (see section 4.1.1) and, after `0x5C`, through 7/8 back to 0.
- `0x51` is the app's "apply setting" command (temperature up/down, auto/manual
  switch). The heater accepted `runType` 1 and 2 and changed its reported `runType`.
  Values were accepted at 14, 20 and 35; the value 8 was ignored (probably below a
  lower limit).
- **No fan-speed command was found.** Switching between run types and changing the
  value did not change the fan speed while the heater was starting or burning. The
  fan followed the heater's own sequence (see 4.1.1). Only the `minFan`/`maxFan`
  limits in the config frame (3.5, not tested) could plausibly affect it.
- **Automatic mode (`runType 2`) was tested for 15 minutes with the values 11, 14, 20,
  26, 29 and 35.** The fan and flame temperature behaved like a thermostat: values up
  to 26 gave the low fan speed (about 1900 rpm, flame temperature falling) and 29 and
  35 gave the high speed (about 3500 rpm, flame temperature rising to about 249). The
  switch point lies between 26 and 29, probably the temperature the heater measured
  at the time. The fan has two plateaus here, not ten steps.
- **Manual mode (`runType 1`) was tested for 15 minutes** (heater burning, state 5,
  each value held 100 s). The fan held a distinct steady speed for each value:

  | Value | Level | Steady fan (rpm) |
  |---|---|---|
  | 14 | 3 | about 2240 |
  | 20 | 5 | about 2600 |
  | 26 | 7 | about 2970 |
  | 32 | 9 | about 3280 |
  | 35 | 10 | about 3500 |

  That is roughly +60 rpm per unit of the value, i.e. manual mode holds a constant
  output per level. The flame temperature stayed within about 240-250 for all
  levels, so it is not a useful level indicator. The value 8 (level 1) was rejected
  by the heater (it kept the previous value), so the lower limit is between 8 and 11
  (11 was accepted). The fan changed to a new plateau within about 15 s of each step.
- The run-type labels were first read the wrong way round in earlier notes; the app's
  string table (`updateModeView`: `true` shows `auto_control_t`, and the app sets
  runType 2 together with `true`) fixes the mapping above.
- The app and the heater do not need the password for any of this (`0` was used).

### 3.4 Set units and voice

```
28 0C 01 [tUnit] [altUnit] FF [voice] 00 00 00 00 01 [crc:2]   (14 bytes)
```

| Field | Meaning |
|---|---|
| `tUnit` | Temperature unit (default `1`) |
| `altUnit` | Altitude unit (default `1`) |
| `voice` | Voice prompt toggle |

### 3.5 Write configuration *(uncertain field order for bytes 12 to 17)*

```
26 12 [devType] [oilType] [heatResetT] [heatStopT] [minOil] [maxOil]
      [minFan:2] [maxFan:2] [igtPlugPower] [workMode] [sysAutoStart]
      [oilCapacity] [oilFlow] 01 [crc:2]                       (20 bytes)
```

The set-timer frame (`TimerActivity.setTimer`) was not decoded.

## 4. Responses (heater to phone)

Layout: `[type] [len] [payload ...]`. Offsets below are byte offsets from the start
of the frame.

### 4.1 `0x5A` run state

| Offset | Size | Field |
|---|---|---|
| 3 | 1 | `runState` |
| 4 | 1 | `warnState` (the app subtracts 1 when it is above 1) |
| 5 | 2 | Supply voltage |
| 7 | 2 | Fan speed |
| 9 | 2 | Electric voltage |
| 11 | 2 | Igniter plug voltage |
| 13 | 2 | Igniter plug current |
| 15 | 1 | Set temperature (ignored while the user is editing settings) |
| 16 | 1 | Pump frequency (Hz) |
| 17 | 1 | Residual oil |
| 18 | 2 | Flame temperature (signed, two's complement) |
| 20 | 2 | Hot-water temperature (signed) |
| 22 | 2 | Water temperature (signed) |
| 24 | 2 | Water pump current |
| 26 | 1 | Residual work time |
| 27 | 1 | On/off flag |
| 32 | 2 | Altitude |
| 34 | 1 | Run type |
| 35 | 1 | Room temperature, signed °C (the vendor app calls it `reservedTRead` and shows it as its main temperature) |

Bytes 28 to 31 are skipped by the parser. Byte 2 is also not read.

#### 4.1.1 Observed values (hardware test, air heater)

A real `0x5A` frame is 39 bytes. The decoding matches the offsets above, with these
notes:

| Field | Observation |
|---|---|
| Supply voltage | `131` while idle: tenths of a volt (13.1 V) |
| Fan speed | rpm, `0` when stopped, about 3500-3800 at the peak |
| Flame temperature | Idle: ambient (about 18-20). Rose to about 224 while burning, then fell during cooldown |
| Igniter plug voltage / current | Rose during state 2 (plug heating, current up to about 800), then back to near 0 |
| Altitude | `0x00C3` (195), a measured value that varies slightly between polls |
| Room temperature (byte 35) | 21 with the heater idle; 29-30 while it was burning (the sensor warms up). The vendor app shows it as its main temperature display |
| Set temperature (byte 15) | Followed `0x51` values; the heater kept its value between runs |
| Hot-water, water temperature, pump current, residual work time | Junk or unrelated on this air heater (no water circuit); ignore |
| **Pump frequency (byte 16)** | **Read 0 the whole time, even with the flame lit. Unverified: it may not be the fuel pump** |
| **On/off flag (byte 27)** | **Read 0 even while running. Do not use it; use `runState`** |

Run states seen (byte 3): `0` idle, `1` fan starts, `2` igniter plug heating (the fan
speeds up to about 3800 rpm and then decays to about 1500), `4` plug off and fan
climbing, `5` flame lit (flame temperature climbing, fan about 3500 rpm), `7` and `8`
shutdown/cooldown (fan about 1500-2400 rpm, flame temperature falling) until `0`.
`3` and `6` were not observed. The names are guesses from the readings.

Timeline of one cold start to a lit flame: about 4 s for state 1, about 130 s of
state 2, about 15 s of state 4, then state 5 from about 250 s. A shutdown from state
5 took roughly 5 minutes to return to `0`.

### 4.2 `0x5C` configuration

| Offset | Size | Field |
|---|---|---|
| 2 | 1 | Device type (`1` opens the wind-machine screen) |
| 3 | 1 | Oil type |
| 4 | 1 | Heat reset temperature (lower setpoint limit) |
| 5 | 1 | Heat stop temperature (upper setpoint limit) |
| 6 | 1 | Min oil |
| 7 | 1 | Max oil |
| 8 | 2 | Min fan |
| 10 | 2 | Max fan |
| 12 | 1 | Igniter plug power |
| 13 | 1 | Work mode |
| 14 | 1 | System auto-start |
| 15 | 1 | Oil capacity |
| 16 | 1 | Oil flow |
| 17 | 4 | Stored password (compared with the user's input) |

### 4.3 `0x5D` board info

| Offset | Size | Field |
|---|---|---|
| 3 | 8 | Serial number (shown as upper-case hex) |
| 11 | 4 | Total run time |
| 15 | 2 | Ignition count |
| 17 | 1 | Temperature unit |
| 18 | 1 | Altitude unit |
| 19 | 1 | Language |
| 20 | 1 | Voice toggle |

### 4.4 `0xA5` set data

| Offset | Size | Field |
|---|---|---|
| 3 | 1 | Run command |
| 4 | 1 | Run type (`0` is coerced to `1`) |
| 5 | 1 | Set temperature (clamped to `heatResetT`..`heatStopT`) |
| 6 | 2 | Altitude |

## 5. Typical session

1. Scan for the device named `Air Heater`, then connect via GATT.
2. Enable notifications on `FFF2` (the vendor app's first choice and what the test
   heater needs); fall back to `FFF1`.
3. Send **Read config** (3.1b) and **Read board info** (3.1). Expect `0x5C` (not
   sent by the test heater) and `0x5D`.
4. If the stored password in `0x5C` differs from the user's, prompt for it and resend.
5. Send **Read set data** (3.2) once to learn `runType`/`setTemp`/`altitude` (`0xA5`).
6. Send the **poll** (control frame, `cmd 0`, 3.3) every 2-3 s with those values;
   each one is answered by a `0x5A` run-state frame.
7. Send **Control** (3.3) with `0x5A` to start or `0x5C` to stop the heater.

## 6. Other observations

- `WsCmdEnum` (heartbeat `"1"`, message `"2"`) belongs to a separate
  websocket/cloud channel (OkHttp). It is not part of the local heater link and
  its server was not examined.
- Several debug strings in the app are in Chinese (for example "读取主板信息",
  "read board info").
- The password offers weak protection. It is a numeric value sent unencrypted
  over BLE.

## 7. Next steps

- Find out why the heater ignores the `0x5C` request (other firmware, a handshake,
  or a heater that was never configured). Compare with a heater the vendor app
  works with.
- Check whether the pump-frequency field (byte 16) is wrong, or whether the pump
  genuinely read 0 (the flame was clearly lit).
- Fan control: if it exists, it is probably the `minFan`/`maxFan` fields of the
  config write (3.5). Reading the current values first is not possible on this
  heater because `0x5C` is not answered.
- Decode the set-timer frame (`TimerActivity.setTimer`).
