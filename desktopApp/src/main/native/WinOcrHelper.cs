using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.IO.MemoryMappedFiles;
using System.Runtime.InteropServices;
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
            if (_engine == null)
            {
                WriteLine("{\"ready\":false,\"error\":\"No Windows OCR language packs are installed.\"}");
                return 2;
            }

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
                    string[] header = cmd.Split(':');
                    if (mapped ? header.Length != 8 :
                        ((header.Length != 6 && header.Length != 7) || header[5] != "BGRA8"))
                        throw new InvalidDataException("Invalid frame header");
                    int count = int.Parse(header[1], CultureInfo.InvariantCulture);
                    int width = int.Parse(header[2], CultureInfo.InvariantCulture);
                    int height = int.Parse(header[3], CultureInfo.InvariantCulture);
                    int stride = int.Parse(header[4], CultureInfo.InvariantCulture);
                    if (count < 4 || count > MaxFrameBytes || width <= 0 || height <= 0 ||
                        stride != width * 4L || count != (long)stride * height)
                        throw new InvalidDataException("Invalid frame dimensions or size");
                    double scale = mapped ? ParseScale(header[5]) :
                        header.Length == 7 ? ParseScale(header[6]) : DefaultScale(width);
                    if (payload.Length != count) payload = new byte[count];
                    if (mapped)
                    {
                        long offset = long.Parse(header[7], NumberStyles.None, CultureInfo.InvariantCulture);
                        if (header[6].Length == 0 || offset > long.MaxValue - count)
                            throw new InvalidDataException("Invalid frame mapping");
                        try
                        {
                            using (var map = MemoryMappedFile.OpenExisting(header[6], MemoryMappedFileRights.Read))
                            using (var view = map.CreateViewStream(offset, count, MemoryMappedFileAccess.Read))
                                ReadFrameBytes(view, payload);
                        }
                        catch (IOException) { WriteLine("{\"ok\":false,\"mapUnavailable\":1}"); continue; }
                        catch (UnauthorizedAccessException) { WriteLine("{\"ok\":false,\"mapUnavailable\":1}"); continue; }
                    }
                    else ReadFrameBytes(input, payload);
                    WriteLine(ProcessFrame(payload, count, width, height, stride, scale, receive.Elapsed.TotalMilliseconds));
                    continue;
                }
                string result = ProcessFile(cmd);
                WriteLine(result);
            }
            return 0;
        }
        catch (Exception ex)
        {
            WriteLine(ErrorResponse(ex));
            return 1;
        }
    }

    private static void ReadFrameBytes(Stream source, byte[] payload)
    {
        for (int pos = 0; pos < payload.Length;)
        {
            int read = source.Read(payload, pos, payload.Length - pos);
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
            return ErrorResponse(ex);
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
        try { return ProcessImage(File.ReadAllBytes(path)); }
        catch (IOException) { return "{\"ok\":false,\"error\":\"Could not read input file\"}"; }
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
            return ErrorResponse(ex);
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
            using (var bitmap = new SoftwareBitmap(BitmapPixelFormat.Bgra8, scaledW, scaledH, BitmapAlphaMode.Ignore))
            {
                if (scaledW == width && scaledH == height)
                {
                    CopyPixels(bitmap, pixels);
                    timings.Convert = sw.Elapsed.TotalMilliseconds;
                }
                else
                {
                    int scaledStride = checked(scaledW * 4);
                    int scaledCount = checked(scaledStride * scaledH);
                    if (_scaledPixels.Length != scaledCount) _scaledPixels = new byte[scaledCount];
                    var destination = GCHandle.Alloc(_scaledPixels, GCHandleType.Pinned);
                    try
                    {
                        ScaleFrame(pixels, count, width, height, stride, scaledW, scaledH,
                            destination.AddrOfPinnedObject(), (uint)scaledStride, (uint)scaledCount, sw, ref timings);
                    }
                    finally { destination.Free(); }
                    var copy = Stopwatch.StartNew();
                    CopyPixels(bitmap, _scaledPixels);
                    timings.Convert += copy.Elapsed.TotalMilliseconds;
                }
                return Recognize(bitmap, width, height, sw, timings);
            }
        }
        catch (Exception ex)
        {
            return ErrorResponse(ex);
        }
    }

    private static IWicFactory _wic;
    private static byte[] _scaledPixels = new byte[0];

    private static string ErrorResponse(Exception ex)
    {
        return "{\"ok\":false,\"errorType\":\"" + EscapeJson(ex.GetType().Name) +
            "\",\"error\":\"" + EscapeJson(ex.Message) + "\"}";
    }

    private static void CopyPixels(SoftwareBitmap bitmap, byte[] pixels)
    {
        using (var writer = new DataWriter())
        {
            writer.WriteBytes(pixels);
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
