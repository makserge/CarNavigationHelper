# Onboard multimedia module CM4 for VW ID.3 (open edition)

License of the project's own materials: **Apache 2.0** (file `LICENSE`). Third-party components retain their own licenses, see section 1.1.

Snapshot date: 2026-12-22. This file contains all decisions and open questions from the prior correspondence.
To continue in a new account: paste this file into the first message and state which section to continue from.

---

## 1. Purpose and architecture

- Compute: Raspberry Pi CM4 on a Waveshare CM4-NANO-B board (55×40 mm), eMMC, Wi-Fi/BT.
- Role of CM4 in the car: **Android Auto source**. Screen, sound, and microphone are taken by the car's head unit. Verified.
- Android 16: confirmed build with working wireless AA (build name to be confirmed, license to be checked, see 1.1).
- Android Auto on the phone side: two options, see 1.2.
- Power and sleep management: ESP32-C3 SuperMini (24/7, deep sleep).
- Navigation: own app carnav (repository CarNavigationHelper, Apache 2.0): MapLibre + Valhalla, offline. Organic Maps not needed.
- GPS: Beitian BN-220, mounted outside in an IP65 enclosure, shielded 4-core cable.
- Storage: eMMC for system only (read-only or minimal writes), microSD High Endurance via Goobay 38656 for music and maps. Logs in tmpfs.
- Enclosure: STRAPUBOX SP 2001 SW 120×60×36 (on hand). **Open risk:** by area calculation it does not fit all modules, see section 9.

### 1.1 Component licenses

Checked against repositories and project pages on 2026-12-22 unless stated otherwise.

| Component | License | Decision |
|---|---|---|
| ESP32 firmware, sync service, schematic, documents (own) | Apache 2.0 | Publish under Apache 2.0 |
| ESP-IDF (including the CAN TWAI driver) | Apache 2.0 | **Use instead of Arduino** |
| arduino-esp32 | LGPL 2.1 (from memory, not verified) | Do not use |
| MapLibre Native | BSD-2 | Used in carnav |
| GraphHopper / Planetiler | Apache 2.0 | Planetiler builds the maps, GraphHopper not needed |
| Valhalla | MIT | Used in carnav |
| OpenMapTiles | code BSD-3, design CC-BY 4.0 | Attribution required |
| OpenStreetMap data | ODbL | Attribution required. Derived databases only under ODbL |
| scrcpy | Apache 2.0 | Debug tool only, not an Android Auto source |
| androidx.car.app | Apache 2.0 (from memory, not verified) | Needed only by our own app under Google AA |
| AARE | **GPL-3.0-or-later** | Separate app, do not copy its code into this project |
| Flywheel | **GPL-3.0** | Alternative to AARE, experimental |
| aasdk / OpenAuto | **GPL-3.0** | Head-unit side, not needed by this project |
| Android Auto app (Google) | proprietary | Not open |
| KonstaKANG builds | contain parts under CC BY-NC-SA 4.0, commercial use prohibited, mirroring prohibited | Do not distribute together with the project |
| AOSP | mostly Apache 2.0, kernel GPL-2.0 | Do not put the image in the repository |
| Raspberry Pi / Wi-Fi / BT firmware | closed binary files (from memory) | Do not distribute, no replacement available |
| KiCad | GPL (the program) | Does not affect your schematic's license. Check the footprint libraries' terms |

**Conclusion:** the project cannot be made entirely "Apache 2.0 only." Everything of our own can be released under Apache 2.0. The Linux kernel remains GPL, Raspberry Pi firmware is closed.

### 1.2 Android Auto: choosing the source ("screen projection")

A library named `screenprojection` could not be found. No open Apache 2.0 implementation of the phone side was found either.

| | Option A: Google Android Auto | Option B: AARE |
|---|---|---|
| Openness | closed app and Google services | GPL-3.0-or-later |
| ID.3 | wireless AA confirmed on your build | not verified on ID.3 |
| Certificate | standard | most factory head units need a certificate and key extracted from the Google app |

- AARE's wiki has a report for VW ID.4 (ICAS3, USB and wireless): works after extracting the key. This is a user report about a related model, not a guarantee for the ID.3.
- The extracted key belongs to Google. **Do not put it in the repository and do not distribute it.** Possible violation of Google's terms and revocation or expiry of the certificate, after which AA would stop working.
- AARE is a young project: per its README, of 78 cars, 32 work, 24 have issues, 22 not yet.
- **Decided on 2026-12-22:** primary option A (Google AA). Option B (AARE) as a test only, on a system copy.
- Do not link our own code with AARE: do not copy its sources (including the protobuf from aasdk), and do not link it as a library. Exchange only between separate programs.

---

## 2. Car and onboard network

- Car: VW ID.3.
- OBD pin 16: +12 V constant. Verified.
- CAN bus sleep: the bus is silent when there are no requests. Verified on the ID.3.
- Battery voltage: 12.4 V asleep, 14.2 V running. Charging 13.8–15.5 V.
- Onboard-network range used for calculations: 12.0–15.5 V.
- The ID.3's hotspot (MIB3) is used for Android Auto.

## 3. Wake and shutdown logic (ESP32)

**Wake:** only by RTC timer (30–60 s). CAN does not wake it: the device only listens, and the bus is silent without requests. Wake by CAN is excluded (confirmed by the user).

**On every wake:**
1. Measure the battery via the divider.
2. If > 13.3 V — the car is on or charging. ESP32 turns on the SSR, CM4 boots.
3. If < 13.3 V — go back to sleep.

**While CM4 is running:**
- Voltage monitoring with hysteresis.
- Forced shutdown when battery < 12.0 V (was 12.3 V, shifted because of the 12.4 V sleep voltage).

**States (state machine):**

| State | Entry | Transition | Timeout |
|---|---|---|---|
| SLEEP | timer, battery < 13.3 V | stay | — |
| SLEEP | timer, battery > 13.3 V | BOOT (SSR ON) | — |
| BOOT | heartbeat `HB` started | WAIT_AA | 60 s, otherwise OFF |
| WAIT_AA | `AA:1` | RUN | 3 min, otherwise OFF |
| RUN | `AA:0` | GRACE | — |
| GRACE | `AA:1` | RUN | 90 s, then OFF |
| RUN / GRACE | no `HB` for 10 s | FORCE (PWR_KEY 3 s, then SSR OFF) | — |
| GRACE | `AA:0` **and** `SYNC:0` | OFF | — |
| OFF | shutdown sent | wait for `DONE` or CM4_OK = LOW | 20 s, then SSR OFF |
| OFF | SSR turned off | SLEEP + 30 min lockout | — |

**Synchronization:**
- `SYNC:1` / `SYNC:0` from the app on the CM4.
- Shutdown only when `AA:0` **and** `SYNC:0`.
- Sync timeout 15 min, then `SYNC_ABORT` and shutdown.
- Sync only while parked at home over Wi-Fi.
- No sync while driving.

**CM4 → ESP32 protocol (UART4, ASCII):** `HB`, `AA:1`, `AA:0`, `SYNC:1`, `SYNC:0`, `DONE`. Hardware signal: CM4_OK (GPIO22).

## 4. Wi-Fi and connectivity

- Single Wi-Fi radio on the CM4: AA works through the ID.3's hotspot.
- Sync at home also uses the same radio, when AA is not active.
- Additional USB Wi-Fi adapter, USB hub, and router are **excluded** (the user does not want extra hardware).
- Ethernet exists on the NANO-B, to be used as an option in the garage.
- Internet on the CM4 is not needed for navigation (offline maps). For online features, internet goes through the ID.3's hotspot if it provides a network (not verified).

## 5. Power schematic (current as of 2026-12-21)

```
OBD pin16 (+12 В) ─[JST-XH]─► F1: FUZETEC FRU40030F (30 В, 4 А)
    ├─► TVS 1,5KE20CA (двунаправленный) на GND_PWR
    ├─► C1 47 µF/35 V + 100 нФ
    ├─► DD4012SA → 3V3 (ESP32, CAN): Ta 220 µF/16 V + 100 нФ
    ├─► Делитель АКБ: 100 кОм (верх) / 18 кОм (низ) → ADC GPIO0 (1 кОм + 100 нФ)
    └─► SSR-DD41F → 12V_SW (управление: 3V3 → 150 Ом → IN+, IN− → GPIO3, 10 кОм на 3V3)
          ├─► вентилятор RPi CM4 FAN 1 (красный +12 В, синий PWM на GPIO12, FG не подключать)
          ├─► C2 47 µF/35 V + 100 нФ
          └─► TSR 3-2450 (вход 12V_SW)
                Rtrim 5,36 кОм (Trim pin 5 → GND pin 3) → выход 5,1 В
                Remote: оставить открытым (включён)
                └─► C: Ta 220 µF/16 V + 100 нФ
                    └─► TPS25942A (IN)
                          EN = IN, DMODE = GND
                          OVP: R3 10 кОм на GND, R1+R2 46,6 кОм на IN (порог ~5,6 В)
                          ILIM: 25,5 кОм на GND (≈ 3,5 А)
                          dVdT: 2,2 нФ на GND
                          FLT → GPIO ESP32 через 10 кОм на 3V3
                          PGOOD: не подключать
                          OUT → 5V → CM4, GPS, D2 1,5KE6,8A (катодом на 5V)
```

**Grounds:** GND_PWR (power, OBD pin 4/5) and GND_SIG (ESP32, CAN, ADC, GPS signals) join at one point at the input connector.

**TPS25942A behavior:** when OVP trips, the output shuts off (cut-off, not clamp). Recovery around 5.2 V, close to the TSR's 5.1 V, verify on the bench.

## 6. Pinout

**ESP32-C3 SuperMini:**
- GPIO0: ADC (battery measurement, active mode only)
- GPIO1: CM4_OK input (through 1 kΩ)
- GPIO3: SSR_IN− (LOW = relay ON, gpio_hold)
- GPIO4: Rs SN65HVD230
- GPIO5: R SN65HVD230 (CAN RX)
- GPIO6: D SN65HVD230 (CAN TX)
- GPIO7: PWR_KEY to CM4 GPIO26 (open-drain, 1 kΩ, ~200 ms LOW pulse)
- GPIO20/21: UART1 RX/TX ↔ CM4 (through 1 kΩ)
- GPIO10: FLT from TPS25942A (recommended, not fixed in firmware)
- Do not use: GPIO2, 8, 9, 18, 19

**CM4 (BCM):**
- GPIO4 (TXD3) → GPS RX; GPIO5 (RXD3) ← GPS TX (3.3 V)
- GPIO8 (TXD4) → ESP32 GPIO20; GPIO9 (RXD4) ← ESP32 GPIO21 (disable SPI0)
- GPIO12: fan PWM
- GPIO22: CM4_OK → ESP32 GPIO1
- GPIO26: PWR_KEY ← ESP32 GPIO7 (gpio-shutdown, 10 kΩ pull-up to 3V3)
- GPIO18/19: not used (audio not needed via AA, free)
- GPIO14/15: not used (UART0). Bluetooth **left enabled** (bug in an earlier version fixed).

**CAN:** SN65HVD230 (3.3 V), 120 Ω terminator disabled, PESD2CAN on the lines (check pinout against the datasheet).

## 7. Components: decisions made

| Function | Choice | Status |
|---|---|---|
| F1 input 12 V | FUZETEC FRU40030F, 30 V, 4 A | Accepted (derating at +60 °C ~3 A) |
| TVS input | 1.5KE20CA | Accepted |
| F2 output 5 V | FUZETEC FRU50030F, 30 V, 5 A | **Remove** from the schematic, TPS25942A limits the current itself |
| TVS 5 V | 1.5KE6.8A | Kept as a filter, not CM4 protection |
| 3.3 V | DD4012SA (Iq ~1.5 mA, to be measured) | Open: if Iq > 100 µA, replace |
| SSR | SSR-DD41F | **Open:** continuous current 1.5 A, while the HW-688 peak is ~2 A at 12 V. Verify per batch |
| 5 V (main) | TSR 3-2450 (input 10–30 V, output 3–6 V) | Chosen, 5.1 V via Rtrim |
| 5 V protection | TPS25942A (OVP 5.6 V cut-off, ILIM 3.5 A) | Chosen |
| Alternative | TPS25200 (clamp 5.25–5.55 V) | Reserve, 0 pcs at TME, 105 pcs at Arrow DE (US) |
| Alternative | TPS25983 (adjustable OVLO, QFN-24) | Reserve, DigiKey DE LNRGER 8,004 pcs, €3.59 |
| Card reader | Goobay 38656 | Kept |
| Fan | RPi CM4 FAN 1 | Kept |
| CAN | SN65HVD230 + PESD2CAN | Kept |
| GPS | BN-220 + IP65 enclosure + 2 m shielded cable | Kept |

### Rejected options (do not revisit without new data)

- TPS25925/25926, TPS25923/25924: clamp 6.1 V and above (above the 6.0 V absolute max for CM4).
- TPS25980, TPS25982, TPS25990: fixed OVLO 3.7 / 7.6 / 16.9 / 3.9 V.
- TPS259573: trip window does not guarantee 5.3–6.0 V under tolerances (k = 4.69–4.72).
- TPS1685, TPS1689: input from 9 V.
- TPS2420, TPS2590, TPS259270: no OVP.
- TPS2592AA / TPS2592B: 15 V.
- LS0504EVT233, LS0505EVD22: OVP 6.2 V.
- NIS6350: clamp 5.6–6.5 V.
- STEF05L: clamp 5.5–6.8 V (type 6.1).
- STEF05SGR: clamp type 5.7 V (below 6 V, but above 5.25 V, not recommended).
- ETA7014S2G: threshold programmable, but the datasheet is not fully open, not verified.
- THN 15-1211: OVP 5.6–8.2 V.
- TSR 3-2450 with OVP: none (this part has no OVP, protection is short-circuit and current only).
- TSR 2-2450, R-78B5.0-2.0: 2 A, insufficient. No OVP.
- Pololu D36V28F5/D30V30F5/D36V50F5: has OVP, threshold not published. PG at +20% (~6 V) is a different function.
- Crowbar on TL431 + BT151: logically does not work (TL431 cannot pull the gate below ~2.5 V).
- Discrete OVP on TL431 + AO3400/AO4407A: does not work in the current schematic, see section 9.

## 8. Orders and suppliers

- **TPS25942ARVCT** (chosen eFuse): TME 127 pcs, €2.33 (1 pc), 25 pcs at €1.62. Scarce item. Snapshot, verify before ordering.
- **TPS259573DSGT** (reserve): TME 187 pcs, €1.11.
- **TPS25200DRVT**: TME 0 pcs; Arrow DE 105 pcs (shipped from the US); Mouser EU 943 pcs (DDP, €1.45 per pc); TI Store out of stock.
- **TSR 3-2450** (not TSR 3-2450A!): Voelkner 701276 (in stock, €30.17), Bürklin 32C804 (1 pc, €30.88), DigiKey DE 9382354 (198 pcs, €31.57).
- **TI DigiKey DE LNRGER (TPS25983)**: 8,004 pcs, €3.59 excl. VAT. Shipped from the US, DDP via UPS/FedEx.
- **Adapter board:** AISLER (NL), from 3 pcs, ENIG, KiCad import.
- **Shipping from US/Japan/Hong Kong:** 19% import VAT + carrier fee + duty by HS code. Not worthwhile for a single chip.
- **Mouser EU DDP:** FedEx shipping €25, total for 10 pcs ≈ €44.
- Reichelt, Conrad, Distrelec not checked for eFuse availability.

## 9. Open questions and risks (top priority first)

1. **The 120×60×36 mm enclosure does not fit the schematic.** By calculation, fill is ~97%, no second tier. The user decided to keep the compact enclosure. Needs either a mockup check or a switch to 150×90×40. Not resolved.
2. **TSR 3-2450 output at +60 °C:** derating 1.5%/K above 50 °C, i.e. ~2.55 A instead of 3 A. For CM4 with peaks of 2–2.5 A the margin is minimal. Measure in the enclosure.
3. **TSR 3-2450 input minimum 10 V**, while the input comes from 12V_SW after the SSR. Check ID.3 battery sag.
4. **SSR-DD41F:** current 1.5 A against a peak of ~2 A. Pinout on your batch not confirmed. Need the markings and continuous current rating.
5. **TSR Remote:** current in Remote Off mode is unknown. Possible replacement of the SSR with Remote, but only after measurement.
6. **TPS25942A OVP recovery:** around 5.2 V against the TSR's 5.1 V output. Verify on the bench.
7. **Short circuit on the 5 V output:** ~18 W, thermal foldback and auto-retry. Check temperature.
8. **Alternative DC-DC schematic:** THN 20-2411WI (mentioned in one query) not verified. Need input range and OVP.
9. **Pololu D36V28F5:** OVP threshold not published. Not used in the current plan.
10. **Navigation:** available in carnav. Map output to the car's screen via Google AA not implemented; for third-party installs outside Google Play, the actual car will likely not show an app with a map.
11. **Android 16 build:** name and version not recorded. Needed for config.txt.
12. **config.txt and ESP32 firmware:** not written. Awaiting schematic confirmation. Firmware on ESP-IDF.
17. **`AA:1` / `AA:0` signals:** the method for detecting AA connection not chosen. For the main option A, check CarConnection from androidx.car.app. For the AARE test the method is not needed yet, it will be needed only when switching to AARE. The state machine (section 3) depends on this.
18. **TPS25942A OVP divider:** at a threshold of around 1.39 V (from memory), the 46.6 kΩ / 10 kΩ divider gives a trip point of ~7.9 V, not 5.6 V. This is above the CM4's maximum (6.0 V). **Check V(OVPR) in the datasheet before ordering.**
19. **ILIM 3.5 A** exceeds the TSR 3-2450's capability (3 A, ~2.55 A at +60 °C). Consider 2.6–2.8 A.
13. **Measurements not yet taken:** sleep current of the whole system with OBD connected (with CM4 off); Iq of DD4012SA; SSR leakage current in OFF; actual CM4 current with Wi-Fi + GPS + microSD.
14. **Wi-Fi antenna:** SMA bulkhead was rejected, the U.FL → SMA cable stays inside the ABS enclosure. Check AA range.
15. **12–24 V parking switch:** available. Must sit before the PPTC (or right after it), ahead of all loads. With the switch open there is no CAN wake.
16. **TPS25942A on the bench:** WQFN-20 soldering with an adapter board, check the thermal pad.

## 10. What's done and what's next (order)

**Done:**
- 12 V and 5 V schematic (see section 5), pinout (section 6).
- ESP32 logic and state machine (section 3).
- eFuse choice: TPS25942A.
- Shopping list (kept separately, not in this file; will rebuild if needed).

**Next:**
1. Confirm the choice of TPS25942A (or TPS25983 / TPS25200).
2. Check the enclosure with a cardboard mockup per section 9.1.
3. Measure DD4012SA Iq, system sleep current, TSR current in Remote Off.
4. Order TSR 3-2450, TPS25942A, adapter board (AISLER).
5. Update netlist and BOM (KiCad).
6. ESP32 firmware (ESP-IDF, TWAI), per the state machine in section 3. `Apache-2.0` SPDX header in every file.
7. config.txt and Android 16 setup (dtparam, UART3/UART4, pwm-fan GPIO12, gpio-shutdown GPIO26).

**AARE test (separate from the main order):**
- System copy (separate image), the main build is not changed.
- Test on the ID.3: USB and wireless, screen image and fields, sound, touch, carnav display.
- Discuss moving to AARE only after the test and after a connection signal has been found for the ESP32.

## 11. Before publishing the repository

- Place `LICENSE` and `NOTICE` alongside it with the rights holder's name.
- Do not add: certificates and keys, Android images, firmware, map files, manufacturer datasheets.
- Credit OpenStreetMap (ODbL).
- Check the licenses of all dependencies that appear in the code.
- For the schematic and board: Apache 2.0 is acceptable. A license written specifically for hardware is CERN-OHL-P, if you want to switch.
