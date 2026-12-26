# DiPlay documentation

Documentation for DiPlay (Android 7.0+ head units) and the NiPlay Nissan/HSAE NTDA3 (API 19) port, organized by responsibility. For historical changelog entries, see [CHANGELOG.md](../CHANGELOG.md).

## User & contributor guides (`guides/`)

- [guides/install.md](guides/install.md) — installation, wireless/USB setup, settings overview, recovery, and diagnostic reports
- [guides/build.md](guides/build.md) — module map (`:mobile`, `:ntda3`, `:ntda3usb`, `:ntda3widi`, `:maphost`, `:home`), toolchain, source and standalone car-test builds
- [guides/compatibility.md](guides/compatibility.md) — head-unit/iOS scope, Geely/Lynk & Co notes, transport/display compatibility notes, and known limits
- [guides/testing.md](guides/testing.md) — host unit tests, feature checks, and pre-release vehicle acceptance checklist
- [guides/privacy.md](guides/privacy.md) — local authentication, diagnostic report storage/redaction, and update checks

## Wireless CarPlay (`wireless/`)

- [wireless/android9-wifi-direct.md](wireless/android9-wifi-direct.md) — legacy Android 7.0–9 `createGroup` and `setWifiP2pChannels` ownership/cleanup limits
- [wireless/existing-wifi.md](wireless/existing-wifi.md) — Existing Wi-Fi / Same LAN backend, dual-stack discovery, and device validation
- [wireless/hotspot-auto-join.md](wireless/hotspot-auto-join.md) — automatic CarPlay hotspot joining requirements, Android 13+ Apple vendor IE repair, rollback, and API observations
- [wireless/smooth-wireless.md](wireless/smooth-wireless.md) — Wi-Fi channel contention, square rotation sizing, experimental frame pacing (`Smooth video`), stats, and backlog recovery
- [wireless/diagnostics.md](wireless/diagnostics.md) — interpreting wireless startup fields, handoff fallback watchdog, and association limits

## Features & display integration (`features/`)

- [features/buffered-audio.md](features/buffered-audio.md) — experimental CarPlay main buffered AAC-LC audio stream protocol and limits
- [features/view-areas.md](features/view-areas.md) — dock placement, split-screen resizing, square rotation view areas, and initial `/info` appearance
- [features/side-panel.md](features/side-panel.md) — experimental CarPlay side panel layout, resizing, tyre-data overlay, and iAP2 findings
- [features/launcher-integration.md](features/launcher-integration.md) — navigation widget, floating map card, Android 11+ / API 19 map-embedding protocols, home-screen bubble, and `:home` sample

## BYD head units (`byd/`)

- [byd/navigation.md](byd/navigation.md) — DiLink 5/5.1 windshield HUD & theme profile, FCE & DiLink 3 cluster guidance, ADB wheel zoom/joystick/volume, call audio, battery, speed, and parked video
- [byd/adb-cluster-video.md](byd/adb-cluster-video.md) — experimental DiLink 4 and Platform 21 ADB independent cluster video routes
- [byd/cluster-music-card.md](byd/cluster-music-card.md) — experimental dashboard Now Playing music card and parked validation steps
- [byd/ambient-lighting.md](byd/ambient-lighting.md) — optional BYD ambient lighting (music following, album art, and car rhythm modes)
- [byd/call-popup.md](byd/call-popup.md) — experimental DiLink 5.0 Android 12L call popup suppression and recovery
- [byd/dilink1-settings-entry-points.md](byd/dilink1-settings-entry-points.md) — DiLink 1.0 (Android 7.1) `VehicleSettings` decoy audit and component routing

## Licenses & notices (`licenses/`)

- [licenses/THIRD_PARTY_NOTICES.md](licenses/THIRD_PARTY_NOTICES.md) — upstream attribution, bundled library licenses (`SpeexDSP`, `Concentus`), runtime dependencies, and authentication asset notices
