# Experimental BYD ADB cluster video (DiLink 4 & Platform 21)

The contributor reported testing this approach on a 2022 BYD Seal with DiLink 4.0 / Android 10. The updated upstream branch still needs a vehicle retest.
It keeps the main CarPlay stream on the head unit and launches a separate Activity
for the instrument-cluster stream. Other firmware has not been vehicle-tested.

## Setup

1. Enable the car's native cluster-map/projection mode.
2. In DiPlay settings, enable **DiLink 4 cluster video via ADB (experimental)**.
3. Tap **Authorize ADB / retry cluster routing** and approve the car's debugging
   prompt. Local ADB must be available; background retries never request approval.
4. Connect or reconnect the iPhone and open Apple Maps. The main CarPlay display
   stays on the head unit while the independent map appears on the cluster.

The route detects the current logical display ID from the exact XDJA-owned
`fission_bg_xdjaVirtualSurface` display at 1920×720. It does not assume display 1.
An absent, ambiguous or mismatched target is rejected. The Activity validates its
per-launch token and actual display before handing its surface to stream 111.
Some firmware reports display 0 to the view; in that case the exact Activity task
is checked in ADB's per-display Activity history.

A successful shell launch is not proof of visible output. Unconfirmed launches
retry after five seconds. Turning the feature off or destroying the host cancels
queued retries and invalidates launch tokens. Failed routing is recorded in the
normal diagnostic export. No stock task is moved and no OEM projection mode is
changed.

## Layout and navigation

The stream and texture buffer remain 1920×720 at 100% scale. The transparent,
non-focusable Activity leaves factory instruments visible. An inactive stream is
covered with black so a disconnected phone does not leave a frozen map behind.

**Cluster safe area · edit box** opens a fitted editor. Drag the green edges;
the outline is mirrored on the cluster during calibration, including before a phone
connects. Opening the editor launches a preview-only window using already authorized
local ADB; it does not start CarPlay or hold the stock map. Keep the car's native
cluster casting active. Dismissing the editor closes a preview-only window and
invalidates pending launches, while an existing CarPlay window remains. Save applies the new
safe area after reconnecting. Cancel keeps the saved mapping. The outline clears
on dismissal or leaving settings. The cluster mapping has its own preference and
does not overwrite the main display's mapping. Reset restores marker-offset-based
placement. A manual replug may still be needed after changing connection settings.

For this mode, an unset dashboard-content choice defaults to **Map with turn card**
(the phone's built-in card). Saved choices are preserved. **Map with custom turn
card** uses DiPlay's existing maneuver overlay, with live placement/size controls.
It reuses upstream’s info strip for phone-supplied arrival time, duration and
remaining distance. Missing totals stay blank. Guidance clears at route end/expiry/disconnect and hides with an inactive
stream. Map orientation is controlled by the phone's cluster stream.

## Scope and credit

DiLink 5/5.1 and public cluster displays take priority even if the ADB switch is
saved. Until an activity confirms the private display, the original virtual stream
remains. If confirmation arrives after CarPlay starts, DiPlay reconnects once to
request 1920×720 and covers the cluster during that transition. Turning off only
the ADB option leaves the saved cluster-map enable preference intact.
When the DiLink 4 ADB option is selected, automatic DiLink 3 cluster-mode
commands are suppressed. The installed AMap adapter package alone cannot identify
the generation: those commands can switch a DiLink 4 cluster to half-screen or
close its native casting. A pending DiLink 3 recovery journal is retained until
the ADB option is deselected. The user-selected native casting mode is preserved.

USB reconnection and colour controls retain the implementations already on main. Automated tests cannot establish visible placement on other cars.

The direct `am start-activity --display … -f 0x18000000` approach follows the legacy
platform-21 implementation published by 寒叙 (@Hanxu4131):
https://github.com/Hanxu4131/BYD-CarPlay (LegacyClusterTarget.kt,
LegacyClusterMap.kt and ClusterMapActivity.kt).

Vehicle testing and feedback: @ojjj13. Implementation and debugging assistance:
ChatGPT/Codex. DiPlay/xcertplay authors and existing licence notices are retained.

## Optional stock map and HUD text

This route is shared with PR #187; there is only one decoder-surface owner.
Stock-map holding defaults off. A selected component/package hold is journaled
before changing OEM state, checked before launch, and restores the exact original
state on failure, stop, or the next app launch after a crash. A failed restoration
retains the journal and retries using already authorized local ADB. If recovery
cannot complete, the next held launch is refused. Until recovery succeeds, the
stock map can remain disabled; force-stop cannot guarantee immediate restoration.

HUD text defaults off and yields to active navigation. Leaving guidance for text
clears maneuver/distance records first. Existing firmware, receiver/version and
signing-certificate restrictions remain. DiLink 4 cluster video does not imply
DiLink 4 HUD support: no verified DiLink 4 HUD receiver profile was supplied with
these PRs. Diagnostic exports include the firmware and installed receiver version,
certificate and permission metadata needed to review a new profile. Do not add
one based only on package presence. Fork application-ID/build changes and deleted
HUD diagnostic tooling from #187 are intentionally excluded.

The separately selected [platform-21 task route](#platform-21-independent-cluster-task-experimental) reuses this
Activity and calibration stream, with a smaller transparent default map region,
AMS placement checks and frame-confirmed retry completion. It does not acquire
this DiLink 4 stock-map hold. The new upstream wiring still needs vehicle testing.

## Platform 21 independent cluster task (experimental)

Adaptation author and source vehicle tester: 寒叙 (@Hanxu4131),
https://github.com/Hanxu4131/BYD-CarPlay. The source adaptation was field-tested on a
2023 BYD Tang DM-i Champion Edition / platform-controller 21. This smaller upstream
integration has not been installed or tested on that vehicle; model year alone is
not an enablement condition or a compatibility guarantee.

Enable **Platform 21 cluster task (experimental)** in the instrument-map settings
while parked, after authorizing local ADB with the existing explicit check. It is
off by default and mutually exclusive with the DiLink 4 direct-task switch.
Turning either direct-task switch on closes the previous task and reconnects the
cluster stream. The general dashboard-map switch must remain enabled.

The route accepts only a unique nonzero logical display whose base record names
`fission_bg_xdjaVirtualSurface`, reports 1920 × 720 and is owned by
`com.xdja.containerservice` (uid 1000). It does not assume display 1, accept an
override/layer-stack number, create a missing display or fall back to the centre
screen. Known DiLink 5/5.1 presentations keep priority. Each independent Activity
checks its task placement through read-only AMS history before admitting a surface;
UUID admission and the existing generation checks reject stale launches.

The route reuses the existing manifest-declared `AdbClusterActivity`, independent
task flags, stream 111 decoder owner and stream safe-area/turn-card settings. It
adds no Activity or permission. The default video/waiting region uses the source
adaptation's centred, half-width 8:3 layout on a transparent canvas. No proprietary
artwork, third-party camera code or runtime authentication files are included.

Failed launches retry quietly every five seconds while the connection owner exists.
A checked target task alone is not output confirmation: the legacy retry stops only
after the current valid texture receives a frame during the active cluster stream.
Disabling the route or disconnecting invalidates pending work. Once a frame was
presented, destruction does not repeatedly reclaim another instrument window.
The explicit **Open cluster window** button starts a fresh recovery attempt when
the user wants that window back.
Texture delivery does not prove physical visibility or preservation of every native
vehicle readout; inspect these while parked on the target firmware.

This route neither acquires the DiLink 4 stock-map hold nor issues DiLink 3 projection
mode commands. Existing recovery journals still retain their normal restoration
behavior. It cannot establish a projection mode that the firmware has not already
made available. No claim is made for cold-start recovery on every firmware.

The source adaptation's separate map/guidance-region editors, L1Mini ordering and
wake recovery, camera coexistence, OEM song publication and vehicle-data addresses
are not part of this patch. The reused upstream safe-area editor is not the complete
source region editor. Those modules require separate scoped review and vehicle tests.
