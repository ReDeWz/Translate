using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

public static class UiaProbe
{
    private const int Subtree = 7, TextPatternId = 10014, TextChangedId = 20015;
    private const int ControlTypeId = 30003, IsPasswordId = 30019, IsOffscreenId = 30022;
    private const int IsTextPatternAvailableId = 30040, FirstScrollProperty = 30053;
    private const int NotSupported = unchecked((int)0x80040204), NotImplemented = unchecked((int)0x80004001);
    private const string Route = "Native COM (CUIAutomation8)";
    private static readonly string[] Stages = {
        "connect", "findDocument", "getVisibleRanges", "runEnumeration", "attributeReads", "total"
    };
    private static readonly string[] ScrollProperties = {
        "HorizontalScrollPercent", "HorizontalViewSize", "VerticalScrollPercent",
        "VerticalViewSize", "HorizontallyScrollable", "VerticallyScrollable"
    };
    private static readonly AttributeSpec[] Attributes = {
        new AttributeSpec(40005, "FontName", typeof(string)),
        new AttributeSpec(40006, "FontSize", typeof(double)),
        new AttributeSpec(40007, "FontWeight", typeof(int)),
        new AttributeSpec(40014, "IsItalic", typeof(bool)),
        new AttributeSpec(40008, "ForegroundColor", typeof(int), true),
        new AttributeSpec(40001, "BackgroundColor", typeof(int), true),
        new AttributeSpec(40030, "UnderlineStyle", typeof(int)),
        new AttributeSpec(40026, "StrikethroughStyle", typeof(int))
    };
    private static readonly CultureInfo Invariant = CultureInfo.InvariantCulture;

    [MTAThread]
    private static int Main(string[] args)
    {
        Thread.CurrentThread.CurrentCulture = Invariant;
        Console.OutputEncoding = new UTF8Encoding(false);
        if (args.Length == 1 && (args[0] == "--help" || args[0] == "-h"))
        {
            Console.WriteLine("UiaProbe.exe [--foreground | --hwnd <hex> | --process <name>] [--delay <s>]");
            Console.WriteLine("             [--iterations N] [--include-text] [--watch <s>] [--json <file>]");
            Console.WriteLine("Default: foreground window after 3 seconds, one iteration, no text output.");
            Console.WriteLine("--watch counts events after sampling; scroll the target yourself when prompted.");
            Console.WriteLine("--json writes (or replaces) a report file. The probe never sends input.");
            return 0;
        }

        Options options;
        if (!Options.TryParse(args, out options))
        {
            Console.Error.WriteLine("Invalid arguments. See --help.");
            return 2;
        }
        try
        {
            try { if (!Native.SetProcessDpiAwarenessContext(new IntPtr(-4))) Native.SetProcessDPIAware(); }
            catch (EntryPointNotFoundException) { Native.SetProcessDPIAware(); }

            if (options.DelayMs > 0) Thread.Sleep(options.DelayMs);
            IntPtr hwnd = FindWindow(options);
            if (hwnd == IntPtr.Zero)
            {
                Console.Error.WriteLine("No visible, non-minimized target window on this desktop.");
                return 3;
            }

            var samples = new List<Sample>();
            for (int i = 0; i < options.Iterations; ++i)
                samples.Add(TakeSample(hwnd, i + 1, options.IncludeText));

            WatchResult watch = options.WatchMs > 0 ? Watch(hwnd, options.WatchMs) : null;
            var timings = Summarize(samples);
            var json = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };
            Print(samples, timings, watch, json);
            if (options.JsonPath != null)
            {
                var report = new { route = Route, includeText = options.IncludeText, iterations = samples, timings, watch };
                File.WriteAllText(options.JsonPath, json.Serialize(report), new UTF8Encoding(false));
            }
            return samples.Any(s => s.issues.Count != 0) || (watch != null && watch.issues.Count != 0) ? 1 : 0;
        }
        catch (Exception ex)
        {
            // Exception messages can contain window names, file paths or provider payloads.
            Console.Error.WriteLine("Probe failed: " + ErrorCode(ex));
            return 1;
        }
    }

    private static IntPtr FindWindow(Options options)
    {
        if (options.Target == "hwnd")
        {
            IntPtr root = Native.GetAncestor(options.Hwnd, 2 /* GA_ROOT */);
            return IsVisible(root) ? root : IntPtr.Zero;
        }
        IntPtr foreground = Native.GetAncestor(Native.GetForegroundWindow(), 2 /* GA_ROOT */);
        if (options.Target == "foreground") return IsVisible(foreground) ? foreground : IntPtr.Zero;

        var ids = new HashSet<uint>();
        foreach (Process process in Process.GetProcessesByName(options.ProcessName))
            using (process) ids.Add((uint)process.Id);
        if (ids.Count == 0) return IntPtr.Zero;
        if (IsVisible(foreground) && ids.Contains(WindowPid(foreground))) return foreground;

        IntPtr first = IntPtr.Zero, shell = Native.GetShellWindow(), taskbar = Native.FindWindow("Shell_TrayWnd", null);
        Native.EnumWindows(delegate(IntPtr hwnd, IntPtr unused) {
            if (hwnd != shell && hwnd != taskbar && ids.Contains(WindowPid(hwnd)) && IsVisible(hwnd))
            {
                first = hwnd;
                return false;
            }
            return true;
        }, IntPtr.Zero);
        return first;
    }

    private static bool IsVisible(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero || !Native.IsWindowVisible(hwnd) || Native.IsIconic(hwnd)) return false;
        int cloaked;
        return Native.DwmGetWindowAttribute(hwnd, 14 /* DWMWA_CLOAKED */, out cloaked, sizeof(int)) != 0 || cloaked == 0;
    }

    private static uint WindowPid(IntPtr hwnd)
    {
        uint pid;
        Native.GetWindowThreadProcessId(hwnd, out pid);
        return pid;
    }

    private static IUIAutomation Connect() { return (IUIAutomation)new CUIAutomation8(); }

    private static Sample TakeSample(IntPtr hwnd, int index, bool includeText)
    {
        var sample = new Sample { index = index };
        IUIAutomation automation = null;
        IUIAutomationElement root = null;
        IUIAutomationCondition condition = null;
        IUIAutomationElementArray elements = null;
        object unsupported = null, mixed = null;
        long start = Now(), stageStart = start;
        string stage = "connect";
        try
        {
            automation = Connect();
            root = automation.ElementFromHandle(hwnd);
            if (root == null) throw new COMException("No root element.", unchecked((int)0x80040201));
            unsupported = automation.GetReservedNotSupportedValue();
            mixed = automation.GetReservedMixedAttributeValue();
            sample.ms[stage] = Ms(Now() - stageStart);

            stage = "findDocument";
            stageStart = Now();
            condition = automation.CreatePropertyCondition(IsTextPatternAvailableId, true);
            // Search the selected HWND only, including the root if it supplies text.
            elements = root.FindAll(Subtree, condition);
            sample.candidates = elements.Length();
            sample.ms[stage] = Ms(Now() - stageStart);
            stage = null;

            for (int i = 0; i < sample.candidates; ++i)
                SampleElement(elements, i, sample, includeText, unsupported, mixed);
        }
        catch (COMException ex)
        {
            if (stage != null) sample.ms[stage] = Ms(Now() - stageStart);
            sample.issues.Add((stage ?? "sampling") + ": " + ErrorCode(ex));
        }
        finally
        {
            Release(elements);
            Release(condition);
            Release(mixed);
            Release(unsupported);
            Release(root);
            Release(automation);
            sample.ms["total"] = Ms(Now() - start);
        }
        return sample;
    }

    private static void SampleElement(IUIAutomationElementArray elements, int i, Sample sample, bool includeText,
        object unsupported, object mixed)
    {
        IUIAutomationElement element = null;
        object patternObject = null;
        IUIAutomationTextRangeArray visible = null;
        var result = new ElementResult { index = i + 1 };
        string stage = "findDocument";
        long start = Now();
        try
        {
            element = elements.GetElement(i);
            if (true.Equals(element.GetCurrentPropertyValue(IsOffscreenId)) ||
                !false.Equals(element.GetCurrentPropertyValue(IsPasswordId)))
            {
                ++sample.skipped;
                return;
            }

            result.controlTypeId = (int)element.GetCurrentPropertyValue(ControlTypeId);
            sample.elements.Add(result);
            patternObject = element.GetCurrentPattern(TextPatternId);
            var pattern = patternObject as IUIAutomationTextPattern;
            if (pattern == null)
            {
                sample.issues.Add("Element " + result.index + ": advertised TextPattern is unavailable.");
                return;
            }
            sample.ms[stage] += Ms(Now() - start);

            stage = "getVisibleRanges";
            start = Now();
            visible = pattern.GetVisibleRanges();
            result.visibleRanges = visible == null ? 0 : visible.Length();
            sample.ms[stage] += Ms(Now() - start);
            stage = null;

            for (int r = 0; r < result.visibleRanges; ++r)
                SampleRange(visible, r, result, sample, includeText, unsupported, mixed);
        }
        catch (COMException ex)
        {
            sample.issues.Add("Element " + result.index + " " + (stage ?? "sampling") + ": " + ErrorCode(ex));
        }
        finally
        {
            if (stage != null) sample.ms[stage] += Ms(Now() - start);
            Release(visible);
            Release(patternObject);
            Release(element);
        }
    }

    private static void SampleRange(IUIAutomationTextRangeArray visible, int r, ElementResult element, Sample sample,
        bool includeText, object unsupported, object mixed)
    {
        IUIAutomationTextRange bounds = null, cursor = null, run = null;
        long start = Now(), attributeTicks = 0;
        try
        {
            bounds = visible.GetElement(r);
            cursor = bounds.Clone();
            run = bounds.Clone();
            int steps = 0;
            // Do not expand the visible start backwards, or read past the visible end.
            while (cursor.CompareEndpoints(Endpoint.Start, bounds, Endpoint.End) < 0)
            {
                CollapseAtStart(run, cursor);
                string segmentation = "format";
                bool advances = false;
                if (++steps <= 10000)
                {
                    advances = TryAdvance(run, cursor, TextUnit.Format);
                    if (!advances)
                    {
                        segmentation = "character";
                        CollapseAtStart(run, cursor);
                        advances = TryAdvance(run, cursor, TextUnit.Character);
                    }
                }
                if (!advances)
                {
                    segmentation = "unsegmented";
                    CollapseAtStart(run, cursor);
                    run.MoveEndpointByRange(Endpoint.End, bounds, Endpoint.End);
                    sample.issues.Add("Element " + element.index + ", range " + (r + 1) +
                        ": no reliable endpoint progress, or the 10000-step guard was reached.");
                }
                if (run.CompareEndpoints(Endpoint.End, bounds, Endpoint.End) > 0)
                    run.MoveEndpointByRange(Endpoint.End, bounds, Endpoint.End);
                // Recheck after clamping so a stale or broken provider cannot widen the sample.
                if (run.CompareEndpoints(Endpoint.Start, cursor, Endpoint.Start) != 0 ||
                    run.CompareEndpoints(Endpoint.End, cursor, Endpoint.Start) <= 0 ||
                    run.CompareEndpoints(Endpoint.End, bounds, Endpoint.End) > 0)
                {
                    sample.issues.Add("Element " + element.index + ", range " + (r + 1) + ": invalid run endpoints.");
                    break;
                }

                ReadRun(run, r + 1, segmentation, element, sample, includeText, unsupported, mixed, ref attributeTicks);

                if (!advances || run.CompareEndpoints(Endpoint.End, bounds, Endpoint.End) >= 0) break;
                cursor.MoveEndpointByRange(Endpoint.Start, run, Endpoint.End);
                if (cursor.CompareEndpoints(Endpoint.Start, run, Endpoint.End) != 0)
                {
                    sample.issues.Add("Element " + element.index + ", range " + (r + 1) + ": range changed during enumeration.");
                    break;
                }
            }
        }
        catch (COMException ex)
        {
            sample.issues.Add("Element " + element.index + ", range " + (r + 1) + ": " + ErrorCode(ex));
        }
        finally
        {
            Release(run);
            Release(cursor);
            Release(bounds);
            sample.ms["attributeReads"] += Ms(attributeTicks);
            sample.ms["runEnumeration"] += Ms(Now() - start - attributeTicks);
        }
    }

    private static void CollapseAtStart(IUIAutomationTextRange run, IUIAutomationTextRange cursor)
    {
        run.MoveEndpointByRange(Endpoint.Start, cursor, Endpoint.Start);
        run.MoveEndpointByRange(Endpoint.End, cursor, Endpoint.Start);
    }

    private static bool TryAdvance(IUIAutomationTextRange run, IUIAutomationTextRange cursor, TextUnit unit)
    {
        try { run.MoveEndpointByUnit(Endpoint.End, unit, 1); }
        catch (COMException ex) { if (ex.ErrorCode == NotImplemented || ex.ErrorCode == NotSupported) return false; throw; }
        return run.CompareEndpoints(Endpoint.Start, cursor, Endpoint.Start) == 0 &&
               run.CompareEndpoints(Endpoint.End, cursor, Endpoint.Start) > 0;
    }

    private static void ReadRun(IUIAutomationTextRange range, int visibleRange, string segmentation,
        ElementResult element, Sample sample, bool includeText, object unsupported, object mixed, ref long attributeTicks)
    {
        string value = null;
        int? textLength = null;
        try
        {
            value = range.GetText(-1) ?? "";
            textLength = value.Length;
        }
        catch (COMException ex) { sample.issues.Add("GetText: " + ErrorCode(ex)); }

        var rectangles = new List<double[]>();
        double[] raw = null;
        try { raw = range.GetBoundingRectangles(); }
        catch (COMException ex) { sample.issues.Add("GetBoundingRectangles: " + ErrorCode(ex)); }
        if (raw != null)
        {
            if (raw.Length % 4 != 0) sample.issues.Add("Invalid rectangle array length.");
            for (int i = 0; i + 3 < raw.Length; i += 4)
            {
                double[] rect = { raw[i], raw[i + 1], raw[i + 2], raw[i + 3] };
                if (rect.Any(n => double.IsNaN(n) || double.IsInfinity(n)) || rect[2] < 0 || rect[3] < 0)
                {
                    sample.issues.Add("Invalid rectangle coordinates.");
                    continue;
                }
                rectangles.Add(rect);
            }
        }

        var attributes = new Dictionary<string, object>();
        long started = Now();
        try
        {
            foreach (AttributeSpec spec in Attributes)
                attributes.Add(spec.Name, ReadAttribute(range, spec, sample, unsupported, mixed));
        }
        finally { attributeTicks += Now() - started; }
        var record = new Dictionary<string, object> {
            { "visibleRange", visibleRange }, { "segmentation", segmentation },
            { "textLength", textLength },
            { "rectangles", rectangles }, { "attributes", attributes }
        };
        if (includeText) record.Add("text", value);
        element.runs.Add(record);
    }

    private static object ReadAttribute(IUIAutomationTextRange range, AttributeSpec spec, Sample sample, object unsupported, object mixed)
    {
        object value = null;
        try
        {
            value = range.GetAttributeValue(spec.Id);
            if (value != null && ReferenceEquals(value, unsupported)) return new { state = "not supported" };
            if (value != null && ReferenceEquals(value, mixed)) return new { state = "mixed" };
            if (value == null || value.GetType() != spec.Type ||
                (value is double && (double.IsNaN((double)value) || double.IsInfinity((double)value))))
            {
                sample.issues.Add(spec.Name + ": unexpected provider value type.");
                return new { state = "error" };
            }
            // UIA COLORREF is 0x00BBGGRR; serialize a conventional RGB string instead.
            if (spec.Color)
            {
                int color = (int)value;
                value = string.Format(Invariant, "#{0:X2}{1:X2}{2:X2}", color & 255, (color >> 8) & 255, (color >> 16) & 255);
            }
            return new { state = "value", value };
        }
        catch (COMException ex)
        {
            if (ex.ErrorCode == NotSupported || ex.ErrorCode == NotImplemented) return new { state = "not supported" };
            sample.issues.Add(spec.Name + ": " + ErrorCode(ex));
            return new { state = "error" };
        }
        finally { Release(value); }
    }

    private static WatchResult Watch(IntPtr hwnd, int milliseconds)
    {
        var result = new WatchResult { seconds = milliseconds / 1000.0 };
        var sink = new EventCounter();
        IUIAutomation automation = null;
        IUIAutomationElement root = null;
        try
        {
            automation = Connect();
            root = automation.ElementFromHandle(hwnd);
            if (root == null) throw new COMException("No root element.", unchecked((int)0x80040201));
            result.textSubscribed = Subscribe(() => automation.AddAutomationEventHandler(TextChangedId, root, Subtree, IntPtr.Zero, sink),
                result, "text");
            result.structureSubscribed = Subscribe(() => automation.AddStructureChangedEventHandler(root, Subtree, IntPtr.Zero, sink),
                result, "structure");
            int[] ids = Enumerable.Range(FirstScrollProperty, ScrollProperties.Length).ToArray();
            result.scrollSubscribed = Subscribe(() => automation.AddPropertyChangedEventHandlerNativeArray(root, Subtree, IntPtr.Zero, sink, ids, ids.Length),
                result, "scroll");
            if (result.textSubscribed || result.structureSubscribed || result.scrollSubscribed)
            {
                Volatile.Write(ref sink.Active, 1);
                Console.Error.WriteLine("Watch active for {0:0.###} s; scroll the target manually now.", result.seconds);
                Thread.Sleep(milliseconds);
            }
        }
        catch (COMException ex) { result.issues.Add("connect: " + ErrorCode(ex)); }
        finally
        {
            Volatile.Write(ref sink.Active, 0);
            if (automation != null && (result.textSubscribed || result.structureSubscribed || result.scrollSubscribed))
            {
                // All handlers belong to this client and are removed on the subscribing MTA thread.
                try { automation.RemoveAllEventHandlers(); }
                catch (COMException ex) { result.issues.Add("remove handlers: " + ErrorCode(ex)); }
            }
            Release(root);
            Release(automation);
            GC.KeepAlive(sink);
        }
        result.textChanged = Interlocked.Read(ref sink.Text);
        result.structureChanged = Interlocked.Read(ref sink.Structure);
        for (int i = 0; i < ScrollProperties.Length; ++i)
            result.scrollChanges.Add(ScrollProperties[i], Interlocked.Read(ref sink.Scroll[i]));
        return result;
    }

    private static bool Subscribe(Action add, WatchResult watch, string name)
    {
        try { add(); return true; }
        catch (COMException ex) { watch.issues.Add("subscribe " + name + ": " + ErrorCode(ex)); return false; }
    }

    private static Dictionary<string, Percentiles> Summarize(List<Sample> samples)
    {
        var result = new Dictionary<string, Percentiles>();
        foreach (string stage in Stages)
        {
            var values = samples.Where(s => s.issues.Count == 0).Select(s => s.ms[stage]).OrderBy(x => x).ToArray();
            result.Add(stage, new Percentiles {
                samples = values.Length,
                p50 = Percentile(values, 0.50),
                p95 = Percentile(values, 0.95)
            });
        }
        return result;
    }

    private static double? Percentile(double[] sorted, double p)
    {
        return sorted.Length == 0 ? (double?)null : sorted[(int)Math.Ceiling(sorted.Length * p) - 1];
    }

    private static void Print(List<Sample> samples, Dictionary<string, Percentiles> totals, WatchResult watch,
        JavaScriptSerializer json)
    {
        Console.WriteLine("Route: " + Route);
        foreach (Sample sample in samples)
        {
            Console.WriteLine("Iteration {0}: {1} candidate(s), {2} skipped, {3} sampled",
                sample.index, sample.candidates, sample.skipped, sample.elements.Count);
            Console.WriteLine("  ms: " + string.Join(", ", Stages.Select(s => s + "=" + sample.ms[s].ToString("F3", Invariant))));
            foreach (ElementResult element in sample.elements)
            {
                string type = element.controlTypeId == 50030 ? " Document" : element.controlTypeId == 50004 ? " Edit" : "";
                Console.WriteLine("  Element {0}: controlTypeId={1}{2}, visibleRanges={3}, runs={4}",
                    element.index, element.controlTypeId, type, element.visibleRanges, element.runs.Count);
                foreach (var run in element.runs) Console.WriteLine("    " + json.Serialize(run));
            }
            foreach (string issue in sample.issues) Console.WriteLine("  Issue: " + issue);
        }
        Console.WriteLine("Nearest-rank percentiles (ms; issue-free iterations only):");
        foreach (string stage in Stages)
        {
            Percentiles t = totals[stage];
            Console.WriteLine("  {0,-17} p50={1} p95={2} n={3}", stage,
                t.p50.HasValue ? t.p50.Value.ToString("F3", Invariant) : "n/a",
                t.p95.HasValue ? t.p95.Value.ToString("F3", Invariant) : "n/a", t.samples);
        }
        if (watch != null) Console.WriteLine("Watch counts: " + json.Serialize(watch));
    }

    private static long Now() { return Stopwatch.GetTimestamp(); }
    private static double Ms(long ticks) { return ticks * (1000.0 / Stopwatch.Frequency); }
    private static string ErrorCode(Exception ex)
    {
        return ex.GetType().Name + " (0x" + ex.HResult.ToString("X8", Invariant) + ")";
    }
    private static void Release(object value)
    {
        if (value != null && Marshal.IsComObject(value)) Marshal.ReleaseComObject(value);
    }

    private sealed class AttributeSpec
    {
        public readonly int Id;
        public readonly string Name;
        public readonly Type Type;
        public readonly bool Color;
        public AttributeSpec(int id, string name, Type type, bool color = false)
        {
            Id = id; Name = name; Type = type; Color = color;
        }
    }

    private sealed class Sample
    {
        public int index, candidates, skipped;
        public readonly Dictionary<string, double> ms = Stages.ToDictionary(s => s, s => 0.0);
        public readonly List<ElementResult> elements = new List<ElementResult>();
        public readonly List<string> issues = new List<string>();
    }

    private sealed class ElementResult
    {
        public int index, controlTypeId, visibleRanges;
        public readonly List<Dictionary<string, object>> runs = new List<Dictionary<string, object>>();
    }

    private sealed class Percentiles
    {
        public int samples;
        public double? p50, p95;
    }

    private sealed class WatchResult
    {
        public double seconds;
        public bool textSubscribed, structureSubscribed, scrollSubscribed;
        public long textChanged, structureChanged;
        public readonly Dictionary<string, long> scrollChanges = new Dictionary<string, long>();
        public readonly List<string> issues = new List<string>();
    }

    [ComVisible(true), ClassInterface(ClassInterfaceType.None)]
    public sealed class EventCounter : IUIAutomationEventHandler, IUIAutomationPropertyChangedEventHandler, IUIAutomationStructureChangedEventHandler
    {
        internal int Active;
        internal long Text, Structure;
        internal readonly long[] Scroll = new long[ScrollProperties.Length];
        public void HandleAutomationEvent(IntPtr sender, int eventId)
        {
            if (Volatile.Read(ref Active) != 0 && eventId == TextChangedId) Interlocked.Increment(ref Text);
        }
        public void HandleStructureChangedEvent(IntPtr sender, int changeType, IntPtr runtimeId)
        {
            if (Volatile.Read(ref Active) != 0) Interlocked.Increment(ref Structure);
        }
        public void HandlePropertyChangedEvent(IntPtr sender, int propertyId, object newValue)
        {
            int index = propertyId - FirstScrollProperty;
            if (Volatile.Read(ref Active) != 0 && index >= 0 && index < Scroll.Length)
                Interlocked.Increment(ref Scroll[index]);
        }
    }

    private sealed class Options
    {
        public string Target = "foreground", ProcessName, JsonPath;
        public IntPtr Hwnd;
        public int DelayMs = -1, Iterations = 1, WatchMs;
        public bool IncludeText;

        public static bool TryParse(string[] args, out Options o)
        {
            o = new Options();
            var seen = new HashSet<string>();
            bool targetChosen = false;
            for (int i = 0; i < args.Length; ++i)
            {
                string option = args[i];
                if (!seen.Add(option)) return false;
                bool isTarget = option == "--foreground" || option == "--process" || option == "--hwnd";
                if (isTarget)
                {
                    if (targetChosen) return false;
                    targetChosen = true;
                    o.Target = option.Substring(2);
                }
                if (option == "--foreground") continue;
                if (option == "--include-text") { o.IncludeText = true; continue; }
                if (++i >= args.Length || args[i].StartsWith("--", StringComparison.Ordinal)) return false;
                string value = args[i];
                switch (option)
                {
                    case "--process":
                        o.ProcessName = value.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)
                            ? value.Substring(0, value.Length - 4) : value;
                        if (string.IsNullOrWhiteSpace(o.ProcessName) || o.ProcessName.IndexOfAny(new[] {'/', '\\', ':'}) >= 0) return false;
                        break;
                    case "--hwnd":
                        if (value.StartsWith("0x", StringComparison.OrdinalIgnoreCase)) value = value.Substring(2);
                        ulong hwnd;
                        if (!ulong.TryParse(value, NumberStyles.AllowHexSpecifier, Invariant, out hwnd) || hwnd == 0) return false;
                        o.Hwnd = new IntPtr(unchecked((long)hwnd));
                        break;
                    case "--delay":
                        if (!Milliseconds(value, out o.DelayMs)) return false;
                        break;
                    case "--watch":
                        if (!Milliseconds(value, out o.WatchMs) || o.WatchMs == 0) return false;
                        break;
                    case "--iterations":
                        if (!int.TryParse(value, NumberStyles.None, Invariant, out o.Iterations) || o.Iterations < 1) return false;
                        break;
                    case "--json":
                        if (string.IsNullOrWhiteSpace(value)) return false;
                        o.JsonPath = value;
                        break;
                    default: return false;
                }
            }
            if (o.DelayMs < 0) o.DelayMs = o.Target == "foreground" ? 3000 : 0;
            return true;
        }

        private static bool Milliseconds(string raw, out int ms)
        {
            ms = 0;
            double seconds;
            if (!double.TryParse(raw, NumberStyles.AllowDecimalPoint, Invariant, out seconds) ||
                !(seconds >= 0 && seconds <= int.MaxValue / 1000.0)) return false;
            ms = (int)Math.Ceiling(seconds * 1000);
            return true;
        }
    }

    private static class Native
    {
        internal delegate bool EnumWindowsProc(IntPtr hwnd, IntPtr data);
        [DllImport("user32.dll")] internal static extern bool EnumWindows(EnumWindowsProc callback, IntPtr data);
        [DllImport("user32.dll")] internal static extern IntPtr GetForegroundWindow();
        [DllImport("user32.dll")] internal static extern IntPtr GetAncestor(IntPtr hwnd, uint flags);
        [DllImport("user32.dll")] internal static extern bool IsWindowVisible(IntPtr hwnd);
        [DllImport("user32.dll")] internal static extern bool IsIconic(IntPtr hwnd);
        [DllImport("user32.dll")] internal static extern IntPtr GetShellWindow();
        [DllImport("user32.dll", CharSet = CharSet.Unicode)] internal static extern IntPtr FindWindow(string className, string windowName);
        [DllImport("user32.dll")] internal static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
        [DllImport("user32.dll")] internal static extern bool SetProcessDpiAwarenessContext(IntPtr context);
        [DllImport("user32.dll")] internal static extern bool SetProcessDPIAware();
        [DllImport("dwmapi.dll")] internal static extern int DwmGetWindowAttribute(IntPtr hwnd, int attr, out int value, int bytes);
    }
}

// Native IUnknown vtables checked against UIAutomationCore.dll's type library.
// Unused slots preserve the ABI and are not callable signatures.
internal enum Endpoint { Start, End }
internal enum TextUnit { Character, Format }

[ComImport, Guid("e22ad333-b25f-460c-83d0-0581107395c9")]
internal class CUIAutomation8 { }

[ComImport, Guid("30cbe57d-d9d0-452a-ab13-7ac5ac4825ee"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IUIAutomation
{
    void Unused03(); void Unused04(); void Unused05();
    IUIAutomationElement ElementFromHandle(IntPtr hwnd);
    void Unused07(); void Unused08(); void Unused09(); void Unused10(); void Unused11(); void Unused12();
    void Unused13(); void Unused14(); void Unused15(); void Unused16(); void Unused17(); void Unused18();
    void Unused19(); void Unused20(); void Unused21(); void Unused22();
    IUIAutomationCondition CreatePropertyCondition(int propertyId, [MarshalAs(UnmanagedType.Struct)] object value);
    void Unused24(); void Unused25(); void Unused26(); void Unused27(); void Unused28(); void Unused29();
    void Unused30(); void Unused31();
    void AddAutomationEventHandler(int eventId, IUIAutomationElement element, int scope, IntPtr cache,
        IUIAutomationEventHandler handler);
    void Unused33();
    void AddPropertyChangedEventHandlerNativeArray(IUIAutomationElement element, int scope, IntPtr cache,
        IUIAutomationPropertyChangedEventHandler handler,
        [In, MarshalAs(UnmanagedType.LPArray, SizeParamIndex = 5)] int[] properties, int count);
    void Unused35(); void Unused36();
    void AddStructureChangedEventHandler(IUIAutomationElement element, int scope, IntPtr cache,
        IUIAutomationStructureChangedEventHandler handler);
    void Unused38(); void Unused39(); void Unused40();
    void RemoveAllEventHandlers();
    void Unused42(); void Unused43(); void Unused44(); void Unused45(); void Unused46(); void Unused47();
    void Unused48(); void Unused49(); void Unused50(); void Unused51(); void Unused52(); void Unused53();
    [return: MarshalAs(UnmanagedType.IUnknown)] object GetReservedNotSupportedValue();
    [return: MarshalAs(UnmanagedType.IUnknown)] object GetReservedMixedAttributeValue();
}

[ComImport, Guid("352ffba8-0973-437c-a61f-f64cafd81df9"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IUIAutomationCondition { }

[ComImport, Guid("d22108aa-8ac5-49a5-837b-37bbb3d7591e"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IUIAutomationElement
{
    void Unused03(); void Unused04(); void Unused05();
    IUIAutomationElementArray FindAll(int scope, IUIAutomationCondition condition);
    void Unused07(); void Unused08(); void Unused09();
    [return: MarshalAs(UnmanagedType.Struct)] object GetCurrentPropertyValue(int propertyId);
    void Unused11(); void Unused12(); void Unused13(); void Unused14(); void Unused15();
    [return: MarshalAs(UnmanagedType.IUnknown)] object GetCurrentPattern(int patternId);
}

[ComImport, Guid("14314595-b4bc-4055-95f2-58f2e42c9855"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IUIAutomationElementArray
{
    int Length();
    IUIAutomationElement GetElement(int index);
}

[ComImport, Guid("32eba289-3583-42c9-9c59-3b6d9a1e9b6a"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IUIAutomationTextPattern
{
    void Unused03(); void Unused04(); void Unused05();
    IUIAutomationTextRangeArray GetVisibleRanges();
}

[ComImport, Guid("ce4ae76a-e717-4c98-81ea-47371d028eb6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IUIAutomationTextRangeArray
{
    int Length();
    IUIAutomationTextRange GetElement(int index);
}

[ComImport, Guid("a543cc6a-f4ae-494b-8239-c814481187a8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IUIAutomationTextRange
{
    IUIAutomationTextRange Clone();
    void Unused04();
    int CompareEndpoints(Endpoint endpoint, IUIAutomationTextRange other, Endpoint otherEndpoint);
    void Unused06(); void Unused07(); void Unused08();
    [return: MarshalAs(UnmanagedType.Struct)] object GetAttributeValue(int attributeId);
    [return: MarshalAs(UnmanagedType.SafeArray, SafeArraySubType = VarEnum.VT_R8)] double[] GetBoundingRectangles();
    void Unused11();
    [return: MarshalAs(UnmanagedType.BStr)] string GetText(int maxLength);
    void Unused13();
    int MoveEndpointByUnit(Endpoint endpoint, TextUnit unit, int count);
    void MoveEndpointByRange(Endpoint endpoint, IUIAutomationTextRange other, Endpoint otherEndpoint);
}

// Borrowed sender/runtime ID pointers are intentionally ignored; callbacks record counts only.
[ComImport, Guid("146c3c17-f12e-4e22-8c27-f894b9b79c69"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IUIAutomationEventHandler
{
    void HandleAutomationEvent(IntPtr sender, int eventId);
}

[ComImport, Guid("40cd37d4-c756-4b0c-8c6f-bddfeeb13b50"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IUIAutomationPropertyChangedEventHandler
{
    void HandlePropertyChangedEvent(IntPtr sender, int propertyId, [MarshalAs(UnmanagedType.Struct)] object newValue);
}

[ComImport, Guid("e81d1b4e-11c5-42f8-9754-e7036c79f054"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IUIAutomationStructureChangedEventHandler
{
    void HandleStructureChangedEvent(IntPtr sender, int changeType, IntPtr runtimeId);
}

