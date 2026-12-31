# librepods-max2 (Private Fork)

Personal standalone fork of [kavishdevar/librepods](https://github.com/kavishdevar/librepods) (`android/rewrite` baseline `6221619`), tailored for **AirPods Max 2 (`A3454`, Purple, firmware `9503472`)** running on **HyperOS 4 / Android 17** with **Vector LSPosed**.

Licensed under **GPLv3** (see [LICENSE](./LICENSE)).

## Key Changes Over `6221619`

- **AirPods Max 2 (`A3454`) protocol & UI**: BLE `0x2D20` model mapping, purple finish byte `0x16`, `Capability.UNKNOWN_70/80` (fixes truncated 31-entry `CAPABILITIES` parsing), over-ear `0x06` wear detection, single-unit `HEADSET (0x01)` battery across Island / Widget / Proximity Card, finish selector and vector icon.
- **Keep-alive & Bluetooth hooks**: BR/EDR L2CAP `PSM 0x1F` server listener + symmetric ATT responder in `ATTManager` (via `hiddenapibypass`), `+XAPL=iPhone,0` HFP rewrite, `A2DP`/`HFP` `setConnectionPolicy` + `HFP.connect` hooks for LibrePods, Android 17 UID-1002 `MediaKeyBridge`, ELF64 bounds checks in `fluoride_hooks.cpp`.
- **Dual-host Smart Routing**: TiPi silent standby join, bounded blind bonded fallback when Max 2 emits no resolvable `0x07` frames, zero-leak synchronous `STREAM_MUSIC` mute without cross-Binder lock stalls, single-shot `activateA2dpDevice()`, and deferred HFP connect (`450ms`).
- **Leak & freeze fixes**: `aacpPackets` capped to 120 entries + `aacpPacketCount`, `MediaController.detach()`, `unregisterTelephonyCallback`, `BLEManager` background single-thread scan worker + LRU caches + reused `Cipher`, `ATTManager` `bearerOpLock` split, `IslandWindow`/`ProximityCardWindow` `updateContext()` teardown and bitmap `remember`.

## Local Build

Set `sdk.dir` (and optionally `ndkPath`) in `android/local.properties` or via `ANDROID_NDK_HOME`, then:

```powershell
Set-Location .\android
cmd /c "gradlew.bat :app:assembleFossDebug --console=plain"
```

## Syncing Upstream

```powershell
git fetch upstream
git log --oneline HEAD..upstream/android/rewrite
```

> Note: Keep this repo private while it carries local `FOSSBillingProvider` / `AppStateEntity` overrides. Drop those two commits before publishing any public fork or PRs.
