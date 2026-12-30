# Goals

Current values are from Ming-yo's device reports or from tests. `unknown` means not measured.

## Input / IME

- Metric: Daqian Zhuyin default candidates and X11/Wayland commit; Google voice input still commits.
- Current: `ZhuyinAndX11UnicodeTest` covers Daqian composition, including 好. On-device Google voice: unknown.
- Target: those tests stay green. Voice input still types Chinese on device.
- Must not regress: no change to `XServerUnicodeInput`, `WaylandTextPaste`, IME commit, X screen size, or touch mapping.

## Frame pacing

- Metric: FF14 Limsa, 1280x720 at 72 Hz, base fps, output fps, frametime.
- Current: custom22 on Fold 7 was DXVK 30→60, frametime about 32 ms, GPU 533–601 MHz. custom26 and custom27 on-device remeasure: unknown.
- Target: no worse than custom22 on that scene.
- Must not regress: with the WinNative thermal setting off, clocks and FPS stay at the custom22 policy for thermal status 0–6. `lsfg_pacer` remains the only fps-target writer.

## Frame generation

- Metric: option-off pipeline matches the previous release; NPU path reports active only when it is running, with per-frame NPU ms and GPU ms.
- Current: custom27 option-off and fallback tests exist. On-device NPU session on Fold 7 and Aura: unknown.
- Target: option off is identical to the previous release. NPU init or parity failure falls back to GPU. LSFG weights come from the user's `Lossless.dll`.
- Must not regress: LSFG 3.1, LSFG 4.0, and ZeroFG 1.3 stay the default GPU path.

## XR

- Metric: GPU usage cap state on the Aura puck; spatial compositor dropped frames.
- Current: cap defaults on for Android XR and off for phones. Aura compositor drops: unknown.
- Target: cap stays available and user-settable on XR only. Compositor dropped frames: 0 on the Aura check from the custom23 device list. (待確認 as a measured bar)
- Must not regress: the cap does not turn on by default off XR.

## Power / thermal

- Metric: who throttled, clock-lock state, GPU MHz, battery watts.
- Current: custom22 Limsa report was 12–13 W. Later custom24/25 reports under throttle were about 9.4–9.7 W with GPU near 315 MHz. custom26/27 watts: unknown.
- Target: WinNative thermal throttling stays off unless the user turns it on. No watt target has been set.
- Must not regress: default off keeps the custom22 clock lock and NOP keepalive, and does not step the FPS ceiling.
