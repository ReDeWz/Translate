# WgcProbe: can WGC follow a scroll?

Measure monitor capture on an **unlocked, interactive Windows desktop**. Compare three runs of the same scroll: callback only, a full BGRA readback, and a dirty-rectangle readback. The probe sends no input, does not move other windows, and never saves pixels.

## Run the comparison

From the repository root in PowerShell, on x64 Windows 11 with the inbox .NET Framework compiler and WinMetadata (build 26100+ for dirty-region metadata):

```powershell
cd tools\spikes\WgcProbe
.\build.cmd
.\bin\WgcProbe.exe --help
foreach ($mode in 'none', 'full', 'dirty') {
    .\bin\WgcProbe.exe --monitor 0 --seconds 10 --readback $mode --json ".\bin\$mode.json"
}
.\bin\WgcProbe.exe --monitor 0 --seconds 3 --exclusion-test --json .\bin\exclusion.json
```

Scroll the same document manually during **each** timed run. Keep resolution, refresh rate, zoom and scroll speed comparable. Also run once idle: a static desktop may deliver very few frames. Use a mostly non-red background at the center of the selected monitor for the exclusion test.

Defaults: primary monitor (`0`), 10 seconds, `none`. Other monitors follow in left-to-right, then top-to-bottom order; these indices are not Windows Settings display numbers. `--seconds` accepts whole seconds from 1 to 3600. The terminal prints aggregate JSON; `--json <file>` also writes the ordered per-frame samples. Exit codes: **0** completed, **1** capture/test/output failure, **2** invalid arguments. A resolution change invalidates the run; restart rather than mix frame sizes.

## Read the numbers

All distributions use nearest rank: `n` is the sample count, `p50` the median rank, `p95` the 95th-percentile rank, and `max` the worst value. No observations means `n: 0` and null percentiles, not zero cost.

| Field | What it measures |
|---|---|
| `monitorCount`, `monitor`, `originPx`, `width`, `height` | Available monitor count, selected index, top-left in virtual desktop pixels (can be negative), and capture dimensions in physical pixels. |
| `seconds`, `framesReceived`, `receivedFps` | Window beginning at StartCapture, non-null frames dequeued within it, and count/seconds. Startup is included. WGC may coalesce updates; this is not the display refresh rate or a dropped-frame count. |
| `callbackIntervalMs`, `renderIntervalMs` | Gaps between consecutive callback entries with frames, and consecutive compositor timestamps of those same frames. For N frames there are N-1 intervals. In the file, `callbackMs` and `renderMs` are relative to the start of the run. |
| `renderToCallbackMs` | Callback-entry QPC minus the frame's [compositor QPC timestamp](https://learn.microsoft.com/en-us/uwp/api/windows.graphics.capture.direct3d11captureframe.systemrelativetime). Includes delivery and queuing, not input-to-paint or pure callback dispatch. Unusable timestamps are omitted from this distribution. |
| `dirtyCount`, `dirtyAreaShare` | Reported rectangles per frame, and the union of their clipped areas divided by monitor area (0..1). Overlaps count once for coverage. Null means reporting unavailable; 0 means a real empty update. |
| `callbackWorkMs` (sample: `workMs`) | Elapsed time from callback entry through dequeue, metadata, coverage calculation and any BGRA readback. Excludes final sample insertion, frame disposal, startup and JSON serialization. This is measured application work, not total compositor/GPU cost. |
| `readback`, `readbackMs`, `bytesCopied` | The selected path and its wall time: texture access, GPU copies, blocking Map, row-pitch-aware copying to a reusable byte array, Unmap and texture release. Bytes per sample include overlapping copies. `none` has no readback times. `full` copies width x height x 4 bytes; `dirty` copies only the clipped rectangles, with one map per nonempty batch. |
| `nonemptyReadbackMs` | Same readback distribution restricted to batches that copied bytes. Compare this with the all-frame distribution: empty dirty batches do not touch the GPU and can make p50 misleading. |
| `features` | Session property readbacks, or an absence/error message. The probe requests cursor off, border off, ReportOnly dirty regions (complete surface retained), and a zero minimum interval (getter in ms). The [border request is not a guarantee](https://learn.microsoft.com/en-us/uwp/api/windows.graphics.capture.graphicscapturesession.isborderrequired); the probe does not request permissions. Unsupported dirty readback never silently measures a full-frame fallback. |

**Decision:** compare full readback and callback work against Robot's 35 ms p50 at 2560x1440. Compare nonempty dirty batches against GDI's 20 ms p50 and the S3 targets of at most 3 ms/batch and 16 ms between updates while scrolling. Inspect p95, frame counts, changed area and bytes copied: dirty rectangles are not fixed-size GDI strips. A cheap copy with late or sparse callbacks does not solve scrolling.

## Verify the overlay stays out of capture

After the timed run, the probe shows its own topmost, non-activating 128 x 96 red window. It samples an inset client rectangle (reported as monitor-relative `rectPx`: x, y, width, height). It checks a **visible control** first, applies `WDA_EXCLUDEFROMCAPTURE` to that HWND, flushes composition, then starts a fresh capture for the same rectangle. Neither snapshot contributes timing samples. The window closes even if the test fails.

A pixel is red-dominant if R >= 160 and exceeds both G and B by at least 64. `controlRedShare` must be at least 0.90; otherwise the result is **INCONCLUSIVE**, not a pass. With a valid control, `excludedRedShare` below 0.10 is **PASS**; otherwise **FAIL**. This tests that the red overlay disappears, not that the compositor reconstructed every underlying pixel. A setup error leaves an error message rather than a verdict.

## Production handoff

The pool has three surfaces; a frame is valid only until disposed. Seed a BGRA cache with a full frame, patch only dirty rows, and hand off owned buffers (or a double-buffered snapshot), never a mapped pointer. Coalesce missed damage or refresh fully after a gap, resize or mode change. Use changed bands to estimate scroll against the previous frame, move verified translations immediately, then queue newly exposed bands with line context for OCR. Keep original text visible until translations verify; use full-frame OCR if band word counts or boxes disagree.
