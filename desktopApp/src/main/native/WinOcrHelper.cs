using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.IO.MemoryMappedFiles;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Text;
using System.Threading;
using Windows.Foundation;
using Windows.Globalization;
using Windows.Graphics.Imaging;
using Windows.Media.Ocr;

using Windows.Storage.Streams;

/// <summary>
/// Persistent native Windows 11 OCR stdio worker built on Windows.Media.Ocr.OcrEngine.
/// Reads one command or image file path per line on stdin and emits one compact UTF-8 JSON line on stdout.
/// Every error reply carries a stable "code" (the app's OcrFailureCode), the exception type and its HRESULT.
/// Exit codes: 0 stdin closed or QUIT, 1 HELPER_FATAL, 2 NO_LANGUAGE_PACK, 3 STARTUP_FAILED, 4 BAD_HEADER_FATAL.
/// </summary>
public static class WinOcrHelper
{
    private const int ProtocolVersion = 4;
    private const int MaxFrameBytes = 134217728;
    private static OcrEngine _engine;

    [MTAThread]
    public static int Main(string[] args)
    {
        Console.InputEncoding = new UTF8Encoding(false);
        Console.OutputEncoding = new UTF8Encoding(false);

        try
        {
            _engine = CreateDefaultEngine();
        }
        catch (Exception ex)
        {
            WriteLine(ErrorReply("ready", "STARTUP_FAILED", ex, ex.Message));
            return 3;
        }
        if (_engine == null)
        {
            WriteLine("{\"ready\":false,\"code\":\"NO_LANGUAGE_PACK\"," +
                "\"error\":\"No Windows OCR language packs are installed.\"}");
            return 2;
        }

        try
        {
            // Emit ready handshake with available OCR languages
            var sb = new StringBuilder(256);
            sb.Append("{\"ready\":true,\"protocol\":").Append(ProtocolVersion).Append(",\"active\":\"");
            AppendJsonEscaped(sb, _engine.RecognizerLanguage.LanguageTag);
            sb.Append("\",\"languages\":[");
            var langs = OcrEngine.AvailableRecognizerLanguages;
            for (int i = 0; i < langs.Count; i++)
            {
                if (i > 0) sb.Append(',');
                sb.Append('"');
                AppendJsonEscaped(sb, langs[i].LanguageTag);
                sb.Append('"');
            }
            sb.Append("]}");
            WriteLine(sb.ToString());

            // Optional single-shot CLI mode for quick testing: win-ocr-helper.exe <imagePath>
            if (args != null && args.Length > 0 && !string.IsNullOrWhiteSpace(args[0]))
            {
                string response = ProcessFile(args[0].Trim());
                WriteLine(response);
                return 0;
            }

            // One buffered stream owns both UTF-8 command lines and their exact binary payloads.
            var input = new BufferedStream(Console.OpenStandardInput(), 65536);
            byte[] payload = new byte[0];
            string line;
            while ((line = ReadCommand(input)) != null)
            {
                string cmd = line.Trim();
                if (cmd.Length == 0) continue;
                if (cmd.Equals("QUIT", StringComparison.OrdinalIgnoreCase)) break;

                if (cmd.StartsWith("LANG:", StringComparison.OrdinalIgnoreCase))
                {
                    string requested = cmd.Substring(5).Trim();
                    WriteLine(SwitchLanguage(requested));
                    continue;
                }

                bool mapped = cmd.StartsWith("FRAME4:", StringComparison.Ordinal);
                if (mapped || cmd.StartsWith("FRAME:", StringComparison.Ordinal))
                {
                    var receive = Stopwatch.StartNew();
                    FrameHeader frame;
                    try
                    {
                        frame = ParseFrameHeader(cmd, mapped);
                    }
                    catch (Exception ex)
                    {
                        if (!(ex is InvalidDataException || ex is FormatException || ex is OverflowException)) throw;
                        // A mapped frame has no payload on the pipe: reject it and read the next command.
                        if (mapped) { WriteLine(ErrorResponse(ex, "BAD_HEADER")); continue; }
                        // A pipe payload follows its header: skip exactly the declared bytes to stay in step.
                        long declared;
                        if (!TryDeclaredCount(cmd, out declared))
                        {
                            WriteLine(ErrorResponse(ex, "BAD_HEADER_FATAL"));
                            return 4;
                        }
                        SkipBytes(input, declared, payload);
                        WriteLine(ErrorResponse(ex, "BAD_HEADER"));
                        continue;
                    }
                    // Grow-only: base frames and smaller region mosaics alternate without reallocating.
                    if (payload.Length < frame.Count) payload = new byte[frame.Count];
                    if (mapped)
                    {
                        try
                        {
                            using (var map = MemoryMappedFile.OpenExisting(frame.MapName, MemoryMappedFileRights.Read))
                            using (var view = map.CreateViewStream(frame.Offset, frame.Count, MemoryMappedFileAccess.Read))
                                ReadFrameBytes(view, payload, frame.Count);
                        }
                        catch (IOException ex) { WriteLine(MapUnavailable(ex)); continue; }
                        catch (UnauthorizedAccessException ex) { WriteLine(MapUnavailable(ex)); continue; }
                    }
                    else ReadFrameBytes(input, payload, frame.Count);
                    WriteLine(ProcessFrame(payload, frame.Count, frame.Width, frame.Height, frame.Stride, frame.Scale,
                        receive.Elapsed.TotalMilliseconds));
                    continue;
                }
                string result = ProcessFile(cmd);
                WriteLine(result);
            }
            return 0;
        }
        catch (Exception ex)
        {
            WriteLine(ErrorResponse(ex, "HELPER_FATAL"));
            return 1;
        }
    }

    private struct FrameHeader
    {
        public int Count, Width, Height, Stride;
        public double Scale;
        public string MapName;
        public long Offset;
    }

    private static FrameHeader ParseFrameHeader(string cmd, bool mapped)
    {
        string[] header = cmd.Split(':');
        if (mapped ? header.Length != 8 :
            ((header.Length != 6 && header.Length != 7) || header[5] != "BGRA8"))
            throw new InvalidDataException("Invalid frame header");
        var frame = new FrameHeader();
        frame.Count = int.Parse(header[1], CultureInfo.InvariantCulture);
        frame.Width = int.Parse(header[2], CultureInfo.InvariantCulture);
        frame.Height = int.Parse(header[3], CultureInfo.InvariantCulture);
        frame.Stride = int.Parse(header[4], CultureInfo.InvariantCulture);
        if (frame.Count < 4 || frame.Count > MaxFrameBytes || frame.Width <= 0 || frame.Height <= 0 ||
            frame.Stride != frame.Width * 4L || frame.Count != (long)frame.Stride * frame.Height)
            throw new InvalidDataException("Invalid frame dimensions or size");
        frame.Scale = mapped ? ParseScale(header[5]) :
            header.Length == 7 ? ParseScale(header[6]) : DefaultScale(frame.Width);
        if (mapped)
        {
            frame.MapName = header[6];
            frame.Offset = long.Parse(header[7], NumberStyles.None, CultureInfo.InvariantCulture);
            if (frame.MapName.Length == 0 || frame.Offset > long.MaxValue - frame.Count)
                throw new InvalidDataException("Invalid frame mapping");
        }
        return frame;
    }

    /// <summary>The byte count a pipe header declares, when it can be read at all.</summary>
    private static bool TryDeclaredCount(string cmd, out long count)
    {
        string[] header = cmd.Split(':');
        count = 0;
        return header.Length >= 2 &&
            long.TryParse(header[1], NumberStyles.None, CultureInfo.InvariantCulture, out count);
    }

    private static void SkipBytes(Stream source, long count, byte[] payload)
    {
        byte[] scratch = payload.Length >= 65536 ? payload : new byte[65536];
        while (count > 0)
        {
            int read = source.Read(scratch, 0, (int)Math.Min(scratch.Length, count));
            if (read == 0) throw new EndOfStreamException();
            count -= read;
        }
    }

    private static void ReadFrameBytes(Stream source, byte[] payload, int count)
    {
        for (int pos = 0; pos < count;)
        {
            int read = source.Read(payload, pos, count - pos);
            if (read == 0) throw new EndOfStreamException();
            pos += read;
        }
    }

    private static double DefaultScale(int width) { return width <= 1400 ? 2.0 : 1.5; }

    private static double ParseScale(string text)
    {
        double value = double.Parse(text, NumberStyles.AllowDecimalPoint, CultureInfo.InvariantCulture);
        if (value != 1.0 && value != 1.5 && value != 2.0) throw new InvalidDataException("Invalid OCR scale");
        return value;
    }

    private static OcrEngine CreateDefaultEngine()
    {
        var engine = OcrEngine.TryCreateFromUserProfileLanguages();
        if (engine != null) return engine;

        var langs = OcrEngine.AvailableRecognizerLanguages;
        if (langs != null && langs.Count > 0)
        {
            return OcrEngine.TryCreateFromLanguage(langs[0]);
        }
        return null;
    }

    private static string SwitchLanguage(string requestedTag)
    {
        try
        {
            if (string.IsNullOrWhiteSpace(requestedTag))
            {
                return "{\"ok\":true,\"active\":\"" + EscapeJson(_engine.RecognizerLanguage.LanguageTag) + "\"}";
            }

            var langs = OcrEngine.AvailableRecognizerLanguages;
            Language best = null;
            foreach (var lang in langs)
            {
                if (lang.LanguageTag.Equals(requestedTag, StringComparison.OrdinalIgnoreCase))
                {
                    best = lang;
                    break;
                }
                if (best == null && lang.LanguageTag.StartsWith(requestedTag + "-", StringComparison.OrdinalIgnoreCase))
                {
                    best = lang;
                }
            }

            if (best != null)
            {
                var next = OcrEngine.TryCreateFromLanguage(best);
                if (next != null)
                {
                    _engine = next;
                }
            }

            return "{\"ok\":true,\"active\":\"" + EscapeJson(_engine.RecognizerLanguage.LanguageTag) + "\"}";
        }
        catch (Exception ex)
        {
            return ErrorResponse(ex, "LANGUAGE_FAILED");
        }
    }

    private static T AwaitWinRt<T>(IAsyncOperation<T> op)
    {
        try
        {
            if (op.Status == AsyncStatus.Started)
            {
                using (var done = new ManualResetEventSlim(false))
                {
                    op.Completed = (info, status) => done.Set();
                    done.Wait();
                }
            }
            if (op.Status == AsyncStatus.Error)
            {
                throw op.ErrorCode ?? new InvalidOperationException("WinRT async operation failed.");
            }
            if (op.Status == AsyncStatus.Canceled)
            {
                throw new OperationCanceledException("WinRT async operation canceled.");
            }
            return op.GetResults();
        }
        finally
        {
            try { op.Close(); } catch { }
        }
    }

    private static string ReadCommand(Stream input)
    {
        using (var buffer = new MemoryStream())
        {
            int b;
            while ((b = input.ReadByte()) >= 0 && b != 10)
            {
                if (buffer.Length >= 32768) throw new InvalidDataException("Invalid command length");
                buffer.WriteByte((byte)b);
            }
            return b < 0 && buffer.Length == 0 ? null : Encoding.UTF8.GetString(buffer.ToArray());
        }
    }

    private static string ProcessFile(string path)
    {
        // The message would carry the path: the reply keeps a fixed one.
        try { return ProcessImage(File.ReadAllBytes(path)); }
        catch (IOException ex) { return ErrorReply("ok", "INPUT_UNREADABLE", ex, "Could not read input file"); }
        catch (UnauthorizedAccessException ex) { return ErrorReply("ok", "INPUT_UNREADABLE", ex, "Could not read input file"); }
    }

    private static string ProcessImage(byte[] bytes)
    {
        var sw = Stopwatch.StartNew();
        var timings = new StageTimings();
        try
        {
            using (var stream = new InMemoryRandomAccessStream())
            {
                using (var writer = new DataWriter(stream))
                {
                    writer.WriteBytes(bytes);
                    AwaitWinRt(writer.StoreAsync());
                    writer.DetachStream();
                }
                stream.Seek(0);
                BitmapDecoder decoder = AwaitWinRt(BitmapDecoder.CreateAsync(stream));
                int origW = (int)decoder.PixelWidth;
                int origH = (int)decoder.PixelHeight;
                int scaledW, scaledH;
                SelectSize(origW, origH, DefaultScale(origW), out scaledW, out scaledH);
                bool scale = scaledW != origW || scaledH != origH;
                SoftwareBitmap bitmap;
                var stage = Stopwatch.StartNew();

                if (scale)
                {
                    var transform = new BitmapTransform
                    {
                        ScaledWidth = (uint)scaledW,
                        ScaledHeight = (uint)scaledH,
                        InterpolationMode = BitmapInterpolationMode.Cubic,
                    };
                    bitmap = AwaitWinRt(decoder.GetSoftwareBitmapAsync(
                        BitmapPixelFormat.Bgra8,
                        BitmapAlphaMode.Premultiplied,
                        transform,
                        ExifOrientationMode.IgnoreExifOrientation,
                        ColorManagementMode.DoNotColorManage));
                }
                else
                {
                    bitmap = AwaitWinRt(decoder.GetSoftwareBitmapAsync(
                        BitmapPixelFormat.Bgra8,
                        BitmapAlphaMode.Premultiplied));
                }

                using (bitmap)
                {
                    timings.Scale = scale ? stage.Elapsed.TotalMilliseconds : 0;
                    timings.Convert = sw.Elapsed.TotalMilliseconds - timings.Scale;
                    return Recognize(bitmap, origW, origH, sw, timings);
                }
            }
        }
        catch (Exception ex)
        {
            return ErrorResponse(ex, "RECOGNITION_ERROR");
        }
    }

    private static void SelectSize(int width, int height, double requestedScale, out int scaledW, out int scaledH)
    {
        uint maxDim = OcrEngine.MaxImageDimension;
        double limit = maxDim > 8 ? maxDim - 8 : maxDim;
        double scale = Math.Min(requestedScale, Math.Min(limit / width, limit / height));
        bool resize = scale > 1.08 || scale < 0.999;
        scaledW = resize ? (int)Math.Max(1, Math.Round(width * scale)) : width;
        scaledH = resize ? (int)Math.Max(1, Math.Round(height * scale)) : height;
    }

    private static string ProcessFrame(byte[] pixels, int count, int width, int height, int stride, double scale, double receiveMs)
    {
        var sw = Stopwatch.StartNew();
        var timings = new StageTimings { Receive = receiveMs };
        try
        {
            int scaledW, scaledH;
            SelectSize(width, height, scale, out scaledW, out scaledH);
            SoftwareBitmap bitmap = AcquireBitmap(scaledW, scaledH);
            if (scaledW == width && scaledH == height)
            {
                CopyPixels(bitmap, pixels, count);
                timings.Convert = sw.Elapsed.TotalMilliseconds;
            }
            else
            {
                int scaledStride = checked(scaledW * 4);
                int scaledCount = checked(scaledStride * scaledH);
                // Grow-only, like the payload: a mosaic between two frames does not reallocate either.
                if (_scaledPixels.Length < scaledCount) _scaledPixels = new byte[scaledCount];
                var destination = GCHandle.Alloc(_scaledPixels, GCHandleType.Pinned);
                try
                {
                    ScaleFrame(pixels, count, width, height, stride, scaledW, scaledH,
                        destination.AddrOfPinnedObject(), (uint)scaledStride, (uint)scaledCount, sw, ref timings);
                }
                finally { destination.Free(); }
                var copy = Stopwatch.StartNew();
                CopyPixels(bitmap, _scaledPixels, scaledCount);
                timings.Convert += copy.Elapsed.TotalMilliseconds;
            }
            return Recognize(bitmap, width, height, sw, timings);
        }
        catch (Exception ex)
        {
            // A bitmap in an unknown state is never reused.
            ReleaseBitmaps();
            return ErrorResponse(ex, "RECOGNITION_ERROR");
        }
    }

    private static IWicFactory _wic;
    private static byte[] _scaledPixels = new byte[0];

    // OCR bitmaps reused across frames, least recently used first out. Three slots keep a base frame size, a
    // second base size (after a scale change) and a region mosaic without a per-frame allocation.
    private static readonly SoftwareBitmap[] _bitmaps = new SoftwareBitmap[3];
    private static readonly int[] _bitmapWidths = new int[3];
    private static readonly int[] _bitmapHeights = new int[3];
    private static readonly long[] _bitmapUses = new long[3];
    private static long _bitmapClock;

    private static SoftwareBitmap AcquireBitmap(int width, int height)
    {
        int victim = 0;
        for (int i = 0; i < _bitmaps.Length; i++)
        {
            if (_bitmaps[i] != null && _bitmapWidths[i] == width && _bitmapHeights[i] == height)
            {
                _bitmapUses[i] = ++_bitmapClock;
                return _bitmaps[i];
            }
            if (_bitmapUses[i] < _bitmapUses[victim]) victim = i; // Empty slots have use 0.
        }
        if (_bitmaps[victim] != null) _bitmaps[victim].Dispose();
        _bitmaps[victim] = null;
        var created = new SoftwareBitmap(BitmapPixelFormat.Bgra8, width, height, BitmapAlphaMode.Ignore);
        _bitmaps[victim] = created;
        _bitmapWidths[victim] = width;
        _bitmapHeights[victim] = height;
        _bitmapUses[victim] = ++_bitmapClock;
        return created;
    }

    private static void ReleaseBitmaps()
    {
        for (int i = 0; i < _bitmaps.Length; i++)
        {
            if (_bitmaps[i] != null) { try { _bitmaps[i].Dispose(); } catch { } }
            _bitmaps[i] = null;
            _bitmapUses[i] = 0;
        }
    }

    private static string ErrorResponse(Exception ex, string code)
    {
        return ErrorReply("ok", code, ex, ex.Message);
    }

    /// <summary>{"ok"|"ready":false,"code","errorType","hresult","error"}; the app logs only code, type and HRESULT.</summary>
    private static string ErrorReply(string status, string code, Exception ex, string message)
    {
        return "{\"" + status + "\":false,\"code\":\"" + code + "\",\"errorType\":\"" + EscapeJson(ex.GetType().Name) +
            "\",\"hresult\":\"" + FormatHresult(ex.HResult) + "\",\"error\":\"" + EscapeJson(message) + "\"}";
    }

    private static string MapUnavailable(Exception ex)
    {
        // A Win32 failure surfaces as HRESULT 0x8007xxxx, where xxxx is the Windows error code.
        int hr = ex.HResult;
        int winError = (hr & unchecked((int)0xFFFF0000)) == unchecked((int)0x80070000) ? hr & 0xFFFF : -1;
        return "{\"ok\":false,\"mapUnavailable\":1,\"code\":\"MAP_UNAVAILABLE\",\"winError\":" +
            winError.ToString(CultureInfo.InvariantCulture) + ",\"errorType\":\"" + EscapeJson(ex.GetType().Name) +
            "\",\"hresult\":\"" + FormatHresult(hr) + "\"}";
    }

    private static string FormatHresult(int hr)
    {
        return "0x" + hr.ToString("X8", CultureInfo.InvariantCulture);
    }

    // 0 untested, 1 works, -1 unavailable on this system.
    private static int _directCopy;

    // WindowsRuntimeBufferExtensions.AsBuffer(byte[], int, int). Its IBuffer is declared against the union
    // "Windows" metadata, which this build does not reference, so it is bound at run time, where both names
    // resolve to the same Windows.Storage.Streams.IBuffer.
    private static readonly MethodInfo _asBuffer = typeof(WindowsRuntimeBufferExtensions).GetMethod("AsBuffer",
        new[] { typeof(byte[]), typeof(int), typeof(int) });

    /// <summary>
    /// Fills the bitmap straight from the managed array: no DataWriter copy and no per-frame buffer. If the
    /// first direct copy fails, every later frame uses the DataWriter route instead.
    /// </summary>
    private static void CopyPixels(SoftwareBitmap bitmap, byte[] pixels, int count)
    {
        if (_directCopy >= 0)
        {
            try
            {
                bitmap.CopyFromBuffer((IBuffer)_asBuffer.Invoke(null, new object[] { pixels, 0, count }));
                _directCopy = 1;
                return;
            }
            catch (Exception ex)
            {
                if (_directCopy == 1) throw;
                _directCopy = -1;
                Console.Error.WriteLine("Direct pixel copy unavailable: " + ex.GetType().FullName + " " +
                    FormatHresult(ex.HResult));
            }
        }
        using (var writer = new DataWriter())
        {
            if (pixels.Length == count) writer.WriteBytes(pixels);
            else
            {
                var exact = new byte[count];
                System.Buffer.BlockCopy(pixels, 0, exact, 0, count);
                writer.WriteBytes(exact);
            }
            bitmap.CopyFromBuffer(writer.DetachBuffer());
        }
    }

    // Use the WIC cubic scaler directly, preserving the BMP decoder's kernel without encoding
    // the frame or building a WinRT stream. CopyFromBuffer fills the OCR bitmap from a reusable buffer.
    private static void ScaleFrame(byte[] pixels, int count, int width, int height, int stride,
        int scaledW, int scaledH, IntPtr destination, uint destStride, uint capacity, Stopwatch sw, ref StageTimings timings)
    {
        if (_wic == null)
            _wic = (IWicFactory)Activator.CreateInstance(Type.GetTypeFromCLSID(new Guid("cacaf262-9370-4615-a13b-9f5539da4c0a")));
        var format = new Guid("6fddc324-4e03-4bfe-b185-3d77768dc90e"); // WIC 32bppBGR: fourth byte is padding.
        var pin = GCHandle.Alloc(pixels, GCHandleType.Pinned);
        IWicBitmap source = null;
        IWicScaler scaler = null;
        try
        {
            _wic.CreateBitmapFromMemory((uint)width, (uint)height, ref format, (uint)stride, (uint)count,
                pin.AddrOfPinnedObject(), out source);
            timings.Convert = sw.Elapsed.TotalMilliseconds;
            _wic.CreateBitmapScaler(out scaler);
            scaler.Initialize((IWicBitmapSource)source, (uint)scaledW, (uint)scaledH, 2); // WICBitmapInterpolationModeCubic
            scaler.CopyPixels(IntPtr.Zero, destStride, capacity, destination);
            timings.Scale = sw.Elapsed.TotalMilliseconds - timings.Convert;
        }
        finally
        {
            if (scaler != null) Marshal.ReleaseComObject(scaler);
            if (source != null) Marshal.ReleaseComObject(source);
            pin.Free();
        }
    }

    // Unused vtable entries are placeholders. The used entries retain their native signatures.
    [ComImport, Guid("ec5ec8a9-c395-4314-9c77-54d7a935ff70"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IWicFactory
    {
        void CreateDecoderFromFilename();
        void CreateDecoderFromStream();
        void CreateDecoderFromFileHandle();
        void CreateComponentInfo();
        void CreateDecoder();
        void CreateEncoder();
        void CreatePalette();
        void CreateFormatConverter();
        void CreateBitmapScaler(out IWicScaler scaler);
        void CreateBitmapClipper();
        void CreateBitmapFlipRotator();
        void CreateStream();
        void CreateColorContext();
        void CreateColorTransformer();
        void CreateBitmap();
        void CreateBitmapFromSource();
        void CreateBitmapFromSourceRect();
        void CreateBitmapFromMemory(uint width, uint height, ref Guid format, uint stride, uint bytes, IntPtr data,
            out IWicBitmap bitmap);
    }

    [ComImport, Guid("00000121-a8f2-4877-ba0a-fd2b6645fb94"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IWicBitmap { }

    [ComImport, Guid("00000120-a8f2-4877-ba0a-fd2b6645fb94"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IWicBitmapSource { }

    [ComImport, Guid("00000302-a8f2-4877-ba0a-fd2b6645fb94"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IWicScaler
    {
        void GetSize();
        void GetPixelFormat();
        void GetResolution();
        void CopyPalette();
        void CopyPixels(IntPtr rect, uint stride, uint bytes, IntPtr data);
        void Initialize(IWicBitmapSource source, uint width, uint height, int interpolation);
    }

    private struct StageTimings
    {
        public double Receive, Convert, Scale, Recognize;
    }

    private static string Recognize(SoftwareBitmap bitmap, int width, int height, Stopwatch sw, StageTimings timings)
    {
        var stage = Stopwatch.StartNew();
        OcrResult ocr = AwaitWinRt(_engine.RecognizeAsync(bitmap));
        timings.Recognize = stage.Elapsed.TotalMilliseconds;
        return SerializeResult(ocr, width, height, sw.ElapsedMilliseconds, timings,
            (double)width / bitmap.PixelWidth, (double)height / bitmap.PixelHeight);
    }

    private static string SerializeResult(OcrResult ocr, int width, int height, long elapsedMs, StageTimings timings,
        double invScaleX, double invScaleY)
    {
        var sb = new StringBuilder(4096);
        sb.Append("{\"ok\":true,\"ms\":");
        sb.Append(elapsedMs);
        sb.Append(",\"receiveMs\":").Append(timings.Receive.ToString("F3", CultureInfo.InvariantCulture));
        sb.Append(",\"convertMs\":").Append(timings.Convert.ToString("F3", CultureInfo.InvariantCulture));
        sb.Append(",\"scaleMs\":").Append(timings.Scale.ToString("F3", CultureInfo.InvariantCulture));
        sb.Append(",\"recognizeMs\":").Append(timings.Recognize.ToString("F3", CultureInfo.InvariantCulture));
        sb.Append(",\"w\":");
        sb.Append(width);
        sb.Append(",\"h\":");
        sb.Append(height);
        sb.Append(",\"lines\":[");

        var lines = ocr.Lines;
        for (int i = 0; i < lines.Count; i++)
        {
            if (i > 0) sb.Append(',');
            var line = lines[i];
            sb.Append("{\"words\":[");
            var words = line.Words;
            for (int w = 0; w < words.Count; w++)
            {
                if (w > 0) sb.Append(',');
                var word = words[w];
                var r = word.BoundingRect;
                sb.Append("{\"l\":");
                sb.Append(FormatDouble(r.X * invScaleX));
                sb.Append(",\"t\":");
                sb.Append(FormatDouble(r.Y * invScaleY));
                sb.Append(",\"r\":");
                sb.Append(FormatDouble((r.X + r.Width) * invScaleX));
                sb.Append(",\"b\":");
                sb.Append(FormatDouble((r.Y + r.Height) * invScaleY));
                sb.Append(",\"text\":\"");
                AppendJsonEscaped(sb, word.Text);
                sb.Append("\"}");
            }
            sb.Append("]}");
        }
        sb.Append("]}");
        return sb.ToString();
    }

    private static string FormatDouble(double value)
    {
        return Math.Round(value, 1).ToString(CultureInfo.InvariantCulture);
    }

    private static void WriteLine(string text)
    {
        Console.WriteLine(text);
        Console.Out.Flush();
    }

    private static string EscapeJson(string input)
    {
        if (string.IsNullOrEmpty(input)) return "";
        var sb = new StringBuilder(input.Length + 8);
        AppendJsonEscaped(sb, input);
        return sb.ToString();
    }

    private static void AppendJsonEscaped(StringBuilder sb, string input)
    {
        if (string.IsNullOrEmpty(input)) return;
        for (int i = 0; i < input.Length; i++)
        {
            char c = input[i];
            switch (c)
            {
                case '"': sb.Append("\\\""); break;
                case '\\': sb.Append("\\\\"); break;
                case '\b': sb.Append("\\b"); break;
                case '\f': sb.Append("\\f"); break;
                case '\n': sb.Append("\\n"); break;
                case '\r': sb.Append("\\r"); break;
                case '\t': sb.Append("\\t"); break;
                default:
                    if (c < 0x20)
                    {
                        sb.Append("\\u");
                        sb.Append(((int)c).ToString("x4", CultureInfo.InvariantCulture));
                    }
                    else
                    {
                        sb.Append(c);
                    }
                    break;
            }
        }
    }
}
