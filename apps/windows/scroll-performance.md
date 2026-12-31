# Windows scroll profiling

## Why a page with a 120 Hz frame loop could still stop moving

The previous host requested a full viewport PNG 200 ms after the last scroll
offset change. On this WebView2 runtime, wheel events reached WinUI while
`CapturePreviewAsync` was pending, then arrived at the DOM in large batches
as the capture completed. The renderer kept running animation callbacks.

An instrumented narrow-window run used eight bursts per site. Both runs
delivered all 144 inputs to WinUI. This machine used the WinUI WebView2
bridge, so the control owned forwarding. The host's manual composition
controller path was inactive. P95 time from the pointer timestamp to the
host handler was 2.1 ms on the first site and 1.8 ms on the second. P95
time spent in the motion rendering callback was 0.5 and 0.6 ms.

| Site | Completed PNG calls during input (ms) | DOM wheel events | Input to scroll frame P95 (ms) | Same build with capture skipped (ms) |
| --- | --- | --- | --- | --- |
| xuzhunzhi.github.io | 367–408 | 67 | 325.4 | 16.5 |
| qhfz.edu.cn | 186–242 | 77 | 172.6 | 16.3 |

With capture skipped, both pages received 144 DOM wheel events. For example,
on the first site a capture started 616 ms into the run and finished at
994 ms. The next burst started during that interval and its first DOM wheel
event arrived at about 993 ms. There were no JS long tasks or full
`body.querySelectorAll('*')` scans during either run.

Changing only the capture format to JPEG, with the old timer still in place,
gave 18.1 and 16.3 ms P95 in ten-burst narrow runs. The final implementation
also waits for 500 ms of quiet and coalesces updates on one timer. This
avoids capturing between closely spaced bursts. Explicit pre-detach refreshes
remain independent of the idle delay. JPEG is lossy and is used only for
temporary neighboring tab images. The current tab stays live.

## Reproduction and measurements

Windows 11, Intel Arc 140V, 2880 × 1800 at 120 Hz, 200% scale. Microsoft Edge
and WebView2 were both 159.0.4402.78. The Windows sources at the branch start
were identical to `25cacb6`. Both Wedged builds were x64 Debug. Use isolated
profiles without user extensions. Run the two HTTPS homepages separately.

1. Give the visible page at least five seconds to settle. Set the vertical
   offset to 450 CSS px with instant scrolling and wait 850 ms. Keep the
   pointer over the page and verify the HWND under it before each burst.
2. Send ten alternating down/up bursts via Win32 mouse wheel input. Each
   burst contains 18 deltas of magnitude 24, spaced by a 14 ms sleep
   (typically 15 ms elapsed), with another 390 ms between bursts. Record
   the send times. Using CDP to inject input would bypass the host.
3. In the page, record passive wheel and document scroll events, actual
   rAF callback times, and a long-task observer. Use
   `performance.timeOrigin + performance.now()` for comparison to the
   sender's wall clock. Check the summed wheel distance per burst before
   matching coalesced events in order. Each burst here delivered ±360 CSS px.
4. Count scroll updates from the first input through 160 ms after the last
   input of each burst. Divide by total window duration for updates/s.
   For rAF, use intervals starting inside these windows. For each input
   find the first rAF after a document scroll at or after the corresponding
   DOM wheel delivery. This is a responsiveness proxy. It cannot identify
   the precise compositor frame affected by each delta or measure scanout.

Each row is one 180-input run. Wedged columns show baseline → fixed.
Edge is a single wide-window reference per site. Actual viewport sizes were
1061 × 653 (docked), 1103 × 653 (collapsed), 603 × 653 (narrow), and
1095 × 650 (Edge), in CSS pixels.

| Site | Window | Scroll updates/s | rAF Hz | rAF P95 (ms) | Input to scroll frame P95 (ms) |
| --- | --- | ---: | ---: | ---: | ---: |
| xuzhunzhi.github.io | Edge | 110.4 | 117.2 | 12.0 | 15.8 |
| | Docked | 81.9 → 111.4 | 111.9 → 118.2 | 16.2 → 12.3 | 394.4 → 16.2 |
| | Collapsed | 82.5 → 110.6 | 118.7 → 115.9 | 11.9 → 12.2 | 422.0 → 21.0 |
| | Narrow | 85.2 → 107.3 | 119.2 → 112.8 | 11.7 → 13.4 | 326.9 → 24.4 |
| qhfz.edu.cn | Edge | 112.0 | 119.0 | 12.1 | 15.7 |
| | Docked | 95.5 → 105.6 | 113.9 → 111.3 | 12.9 → 13.2 | 230.0 → 15.6 |
| | Collapsed | 75.0 → 111.2 | 117.3 → 116.3 | 12.1 → 12.0 | 317.9 → 20.1 |
| | Narrow | 89.5 → 111.9 | 111.7 → 117.2 | 16.3 → 12.3 | 185.4 → 19.0 |

No run in the table recorded a JS long task. The baseline docked school
homepage had one resize during sampling. Live content, system load and
input timing vary. Nine within-burst gaps across the table exceeded 30 ms,
eight of them in the fixed narrow runs (maximum 72 ms). Small changes in
rAF cadence should be interpreted with care. The largest change was in
the delay between native input and page movement.

A separate experiment with 650 ms pauses and Dark Reader 4.9.138 installed
had within-burst gaps up to 808 ms under load. It is excluded from the
comparison. A capture already in progress can still overlap new input.

## Functional checks

- On the first site, the sticky header with a top address bar moved from
  68 to 38 CSS px from the top. With a bottom address bar, a synthetic
  touch swipe moved the mobile dock from 78 to 48 CSS px from the bottom.
  Both retained a 653 CSS px viewport height.
- With Dark Reader enabled in the isolated profile, the school homepage
  reported dynamic dark mode. The first site retained its dark gold colors.
- During a touch swipe across the address bar, a mid-gesture desktop
  capture showed the live school page and the neighboring tab preview.

## Switching immediately after scrolling

The sidebar could activate a tab without showing its preview. The host
removed the old surface in the same UI turn that attached the new one.
A previously loaded document could still have no frame ready after
reattachment. Scrolling also invalidates the cached scroll position before
the next idle capture. In a local reproduction on 861515a, frame 105 of
192 had a uniform web area (mean 32, standard deviation 0). The external
QA capture also showed a white web area with the sidebar intact.

The host now keeps the outgoing surface underneath the incoming one and
uses a transparent WebView2 default background. A decoded preview, when
available, covers both surfaces. Only the current transition may clear
that image. The host waits for document availability, XAML rendering,
two browser animation frames after DOM readiness and a compositor commit.
This provides a paint opportunity. It cannot certify physical display
presentation. A 500 ms timeout bounds the wait if rendering stalls.
These checks run once per handoff and leave the scroll timer unchanged.

### Desktop capture on the delivery build

In a 2660 × 1580 window with Dark Reader 4.9.138, start both sites at
57% of their scroll range. Send four Windows wheel pulses spaced 18 ms
apart, then press the other sidebar tab about 48 ms after the last pulse.
Repeat in both directions, alternating wheel direction each round. Check
the visible URL and scroll offset after each activation. The observed
offsets were 658–1058 of 1154 CSS px on xuzhunzhi.github.io and 6141–6541
of 10774 CSS px on qhfz.edu.cn.

| Capture | Round trips | Decoded frames | White | Empty gray | Median interval |
| --- | ---: | ---: | ---: | ---: | ---: |
| Desktop screenshot sequence | 10 | 503 | 0 | 0 | 41.75 ms |
| DXGI desktop duplication | 10 | 629 | 0 | 0 | 9 ms |

Scan every decoded frame at quarter scale, excluding the left 145 columns.
Flag a mean channel value above 210 or a standard deviation below 9.
The DXGI stream omitted duplicate frames and all 20 site changes were
visible in the recording. Neither recording samples every monitor refresh.

A separate wheel test used eight bursts of five pulses per layout. For
each of the seven resumptions, measure time to the first captured web
region with mean absolute pixel difference above 0.6. All 42 resumptions
completed within 85 ms. These desktop observations include sampling
delay and use a different metric from the browser timings above.

| Site | Max docked | Max collapsed | Max narrow |
| --- | ---: | ---: | ---: |
| xuzhunzhi.github.io | 85 ms | 74 ms | 84 ms |
| qhfz.edu.cn | 67 ms | 64 ms | 50 ms |
