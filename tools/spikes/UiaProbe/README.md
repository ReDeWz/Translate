# UIA Probe - measure whether UI Automation can replace OCR

This is Curtain Translator spike A (T2/S2). It measures provider-reported visible text, geometry, typography, and event counts. **It does not yet establish that Chrome or Edge can replace OCR.** A run on an interactive desktop, with known text and a reference screenshot, is required.

## Quick start

From the repository root in an ordinary PowerShell on the same desktop as the target:

```powershell
.\tools\spikes\UiaProbe\build.cmd
cd .\tools\spikes\UiaProbe
.\bin\UiaProbe.exe --help
.\bin\UiaProbe.exe --foreground --delay 5 --iterations 20 --watch 10 --json .\bin\chrome.json
```

Focus Chrome during the delay, keep its viewport still during sampling, then scroll manually when **Watch active** appears (the prompt goes to stderr; it must not take focus from Chrome). Keep the selected window open throughout. Only add **--include-text** when the visible contents, including browser controls, are safe to record.

| Option | Meaning |
| --- | --- |
| `--foreground` | Pick the foreground top-level window once after the delay. Default selector. |
| `--hwnd <hex>` | Pick the window with the specified hexadecimal handle (optional 0x prefix); a child handle maps to its top-level window. |
| `--process <name>` | Prefer the foreground window of that executable; otherwise use the first visible matching window in window enumeration order (desktop and primary taskbar excluded from fallback). The .exe suffix is optional. This can pick a different window of the same app; prefer --foreground for evidence. |
| `--delay <s>` | Wait before picking a window. Defaults to 3 s for foreground, otherwise 0. Decimal seconds use a dot. |
| `--iterations N` | Sample the same window N times, default 1. No artificial pause between samples. |
| `--include-text` | Add the provider's raw run text to console and JSON. Without it there is no text field, though the probe reads the text internally to count it. Password controls identified by UIA are skipped even with this flag. |
| `--watch <s>` | After sampling, count TextChanged, StructureChanged and the six ScrollPattern property changes (scroll percent, view size and scrollable flag on each axis) in the window subtree. No sender, event payload or scroll action is logged. |
| `--json <file>` | Also write the report as UTF-8 JSON. An existing file at that path is replaced. |

The probe uses native **CUIAutomation8** with declared COM interfaces and an MTA client. Build needs only the Windows x64 .NET Framework compiler and in-box assemblies. The probe does not interact with target controls: no input, selection, scrolling, focus changes or navigation.

## Read the report

- **Candidates / skipped / elements:** Candidates advertise TextPattern in the target subtree. The probe skips offscreen controls and controls reported as passwords. Element indices are local to a sample; use control type **50030 (Document)** to distinguish browser document content from **50004 (Edit)** controls such as the address bar. Separate providers may overlap or duplicate text.
- **visibleRanges / visibleRange / segmentation:** The element's range count and the run's one-based range index. Degenerate ranges emit no runs. The probe walks by provider-defined Format boundaries, clipped to each visible range. Character movement is tried when Format cannot advance. If neither advances reliably or the 10,000-step guard is reached, the remaining span is marked unsegmented; mixed attributes are never guessed. Providers can substitute a coarser unit for Format, so a format run can still contain mixed attributes.
- **textLength / text:** UTF-16 code units, not glyphs or grapheme clusters. A failed text read gives a null length; optional text is as returned by the provider, including whitespace and object markers.
- **rectangles:** Zero or more **[left, top, width, height]** rectangles in physical screen pixels. Monitor offsets can be negative. A wrapped or partially visible run can report several rectangles; do not union across line breaks. These are provider text bounds, not glyph-ink masks or proof of visibility. Validate them against a capture at the same DPI and window position.
- **attributes:** FontName is the reported family; FontSize is in points; FontWeight is a numeric Windows weight (e.g. 400 regular, 700 bold); IsItalic is Boolean. ForegroundColor and BackgroundColor convert native COLORREF to #RRGGBB; there is no alpha. UnderlineStyle and StrikethroughStyle are UIA TextDecorationLineStyleEnum values (0 = none). Each attribute is **value**, **not supported**, or **mixed**. **error** means a read failed or returned an unexpected type; it is not evidence that the attribute is unsupported. A value may be a provider default, not the actual font face, CSS color or composited background.
- **ms / timings:** Connect includes client creation, HWND lookup in UIA and sentinel setup. FindDocument includes TextPattern search, candidate checks and pattern acquisition. GetVisibleRanges includes getting the range arrays and their lengths. RunEnumeration includes range access, endpoint movement, text reads, boxes and run construction, excluding AttributeReads. Total is elapsed sampling time including cleanup, but excludes CLI window selection, delay, serialization and the watch. The nearest-rank p50/p95 summarize issue-free iterations only; the count is reported for every stage. An unused stage is 0 ms. Compare the first sample separately with subsequent samples; UIA or the provider may cache work.
- **watch:** Counts by event or property and whether each subscription succeeded. Compare equal-length idle and manual-scroll trials. A successful subscription with zero events is different from registration failure. Structure/text events are not uniquely caused by scroll; applications can also scroll without reporting any of these events.

Exit codes: **0** = completed (possibly no TextPattern or no text), **1** = failure or partial results (see issues), **2** = bad arguments, **3** = no usable target (no report written).

## Evidence to collect

1. Open a non-sensitive local test page with known font families, sizes, weights, italic, distinct foreground/background colors, underline and strike-through. Include a wrapped line, a link, a partially clipped line, and enough content to scroll. Repeat for Edge and Firefox; use equivalent native documents for Notepad, Word and the PDF viewer. Record OS, app version, browser accessibility settings, zoom, and display scaling (test at 100% and a scaled display, such as 125%).
2. Keep the viewport fixed. On the synthetic fixture only, run once with --include-text and compare **document** runs to the expected visible strings and style changes. Check for omissions, duplicates and extra off-viewport text. Match each rectangle against a contemporaneous full-screen screenshot in physical pixels; record coverage and edge error, not just whether the array was nonempty. Judge typography against the fixture, including background defaults that may not describe the rendered page.
3. Run at least 20 iterations without --include-text, first on the fixed viewport and again after scrolling to new text. Compare total p50/p95, coverage and box fidelity against OCR on the same viewport. Run an idle watch and a same-length manual-scroll watch to check whether scroll-related event counts rise. Zero events cannot replace polling; a fast empty result cannot replace OCR.

| App | Document text found (y/n) | Boxes accurate (y/n) | Attributes supported and verified | Total p50 ms | Events on scroll vs idle |
| --- | --- | --- | --- | ---: | --- |
| Chrome | Pending | Pending | Pending | - | Pending |
| Edge | Pending | Pending | Pending | - | Pending |
| Firefox | Pending | Pending | Pending | - | Pending |
| Notepad | Pending | Pending | Pending | - | Pending |
| Word | Pending | Pending | Pending | - | Pending |
| PDF in Edge | Pending | Pending | Pending | - | Pending |

Local smoke checks: build and --help passed, native COM activation succeeded, and a synthetic range verified clipping, format splits, rectangle and attribute output, text opt-in, and percentiles. The sandbox desktop returned no visible target for Explorer or foreground (exit 3); this is not browser or OCR evidence. Keep OCR available for missing TextPattern, untrustworthy geometry, unsupported or mixed styles, or slow providers.

References: [visible ranges](https://learn.microsoft.com/en-us/windows/win32/api/uiautomationclient/nf-uiautomationclient-iuiautomationtextpattern-getvisibleranges), [bounding rectangles](https://learn.microsoft.com/en-us/windows/win32/api/uiautomationclient/nf-uiautomationclient-iuiautomationtextrange-getboundingrectangles), [format-unit movement](https://learn.microsoft.com/en-us/windows/win32/api/uiautomationclient/nf-uiautomationclient-iuiautomationtextrange-moveendpointbyunit), [text attribute IDs and types](https://learn.microsoft.com/en-us/windows/win32/winauto/uiauto-textattribute-ids).

