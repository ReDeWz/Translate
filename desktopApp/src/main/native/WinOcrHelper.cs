using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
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
    private static OcrEngine _engine;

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
            sb.Append("{\"ready\":true,\"protocol\":2,\"active\":\"");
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

                if (cmd.StartsWith("FRAME:", StringComparison.Ordinal))
                {
                    int count = int.Parse(cmd.Substring(6), CultureInfo.InvariantCulture);
                    if (count < 54 || count > 134217728) throw new InvalidDataException("Invalid frame size");
                    var bytes = new byte[count];
                    for (int pos = 0; pos < count;)
                    {
                        int read = input.Read(bytes, pos, count - pos);
                        if (read == 0) throw new EndOfStreamException();
                        pos += read;
                    }
                    WriteLine(ProcessImage(bytes));
                    continue;
                }
                string result = ProcessFile(cmd);
                WriteLine(result);
            }
            return 0;
        }
        catch (Exception ex)
        {
            WriteLine("{\"ok\":false,\"error\":\"" + EscapeJson(ex.Message) + "\"}");
            return 1;
        }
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
            return "{\"ok\":false,\"error\":\"" + EscapeJson(ex.Message) + "\"}";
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
                uint origW = decoder.PixelWidth;
                uint origH = decoder.PixelHeight;
                uint maxDim = OcrEngine.MaxImageDimension;

                // Smart WIC cubic upscaling boosts Windows.Media.Ocr recall dramatically on 10-14px desktop UI fonts
                double desiredScale = (origW <= 1400) ? 2.0 : 1.5;
                double maxAllowedScale = Math.Min(
                    (double)(maxDim > 8 ? maxDim - 8 : maxDim) / Math.Max(1u, origW),
                    (double)(maxDim > 8 ? maxDim - 8 : maxDim) / Math.Max(1u, origH));
                double scale = Math.Min(desiredScale, maxAllowedScale);

                SoftwareBitmap bitmap;
                double invScaleX = 1.0;
                double invScaleY = 1.0;

                if (scale > 1.08 || scale < 0.999)
                {
                    uint scaledW = (uint)Math.Max(1, Math.Round(origW * scale));
                    uint scaledH = (uint)Math.Max(1, Math.Round(origH * scale));
                    var transform = new BitmapTransform
                    {
                        ScaledWidth = scaledW,
                        ScaledHeight = scaledH,
                        InterpolationMode = BitmapInterpolationMode.Cubic,
                    };
                    bitmap = AwaitWinRt(decoder.GetSoftwareBitmapAsync(
                        BitmapPixelFormat.Bgra8,
                        BitmapAlphaMode.Premultiplied,
                        transform,
                        ExifOrientationMode.IgnoreExifOrientation,
                        ColorManagementMode.DoNotColorManage));
                    invScaleX = (double)origW / scaledW;
                    invScaleY = (double)origH / scaledH;
                }
                else
                {
                    bitmap = AwaitWinRt(decoder.GetSoftwareBitmapAsync(
                        BitmapPixelFormat.Bgra8,
                        BitmapAlphaMode.Premultiplied));
                }

                using (bitmap)
                {
                    OcrResult ocr = AwaitWinRt(_engine.RecognizeAsync(bitmap));
                    sw.Stop();
                    return SerializeResult(ocr, (int)origW, (int)origH, sw.ElapsedMilliseconds, invScaleX, invScaleY);
                }
            }
        }
        catch (Exception ex)
        {
            return "{\"ok\":false,\"error\":\"" + EscapeJson(ex.Message) + "\"}";
        }
    }

    private static string SerializeResult(OcrResult ocr, int width, int height, long elapsedMs, double invScaleX, double invScaleY)
    {
        var sb = new StringBuilder(4096);
        sb.Append("{\"ok\":true,\"ms\":");
        sb.Append(elapsedMs);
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
