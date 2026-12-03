using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using WindowsRuntimeMarshal = System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeMarshal;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using ApiInformation = Windows.Foundation.Metadata.ApiInformation;
using Windows.Graphics;
using Windows.Graphics.Capture;
using Windows.Graphics.DirectX;
using Windows.Graphics.DirectX.Direct3D11;
using Fields = System.Collections.Generic.Dictionary<string, object>;

[ComImport, Guid("3628E81B-3CAC-4C60-B7F4-23CE0E0C3356"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IGraphicsCaptureItemInterop
{
    void CreateForWindow(IntPtr hwnd, ref Guid iid, out IntPtr item);
    void CreateForMonitor(IntPtr monitor, ref Guid iid, out IntPtr item);
}

[ComImport, Guid("A9B3D012-3DF2-4EE3-B8D1-8695F457D3C1"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IDirect3DDxgiInterfaceAccess
{
    void GetInterface(ref Guid iid, out IntPtr texture);
}

sealed class Display
{
    public IntPtr Handle;
    public Rectangle Bounds;
    [StructLayout(LayoutKind.Sequential)] internal struct Rect { public int Left, Top, Right, Bottom; }
    delegate bool MonitorProc(IntPtr monitor, IntPtr dc, ref Rect rect, IntPtr data);
    [DllImport("user32", SetLastError=true)] static extern bool EnumDisplayMonitors(IntPtr dc, IntPtr clip, MonitorProc callback, IntPtr data);
    [DllImport("user32", SetLastError=true)] internal static extern bool SetProcessDpiAwarenessContext(IntPtr context);
    public static List<Display> All()
    {
        var list = new List<Display>();
        MonitorProc collect = delegate(IntPtr h, IntPtr dc, ref Rect r, IntPtr data) {
            list.Add(new Display { Handle=h, Bounds=Rectangle.FromLTRB(r.Left,r.Top,r.Right,r.Bottom) });
            return true;
        };
        if (!EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, collect, IntPtr.Zero))
            throw new Win32Exception();
        return list.OrderByDescending(m => m.Bounds.Location == Point.Empty)
                   .ThenBy(m => m.Bounds.Left).ThenBy(m => m.Bounds.Top).ToList();
    }
    public GraphicsCaptureItem Item()
    {
        var factory = (IGraphicsCaptureItemInterop)WindowsRuntimeMarshal.GetActivationFactory(typeof(GraphicsCaptureItem));
        Guid iid = new Guid("79C3F95B-31F7-4EC2-A464-632EF5D30760"); // IGraphicsCaptureItem
        IntPtr ptr;
        factory.CreateForMonitor(Handle, ref iid, out ptr);
        try { return (GraphicsCaptureItem)Marshal.GetObjectForIUnknown(ptr); }
        finally { Marshal.Release(ptr); }
    }
}

// D3D11 COM ABI: slots include IUnknown and (for the context) ID3D11DeviceChild.
sealed class Gpu : IDisposable
{
    [StructLayout(LayoutKind.Sequential)] struct TextureDesc
    {
        public uint Width, Height, MipLevels, ArraySize, Format, SampleCount, SampleQuality,
                    Usage, BindFlags, CPUAccessFlags, MiscFlags;
    }
    [StructLayout(LayoutKind.Sequential)] struct Box { public uint Left, Top, Front, Right, Bottom, Back; }
    [StructLayout(LayoutKind.Sequential)] struct Mapped { public IntPtr Data; public uint RowPitch, DepthPitch; }
    [DllImport("d3d11")] static extern int D3D11CreateDevice(IntPtr adapter, uint driver, IntPtr software, uint flags,
        IntPtr levels, uint count, uint sdkVersion, out IntPtr device, out uint level, out IntPtr context);
    [DllImport("d3d11")] static extern int CreateDirect3D11DeviceFromDXGIDevice(IntPtr dxgi, out IntPtr inspectable);
    delegate int CreateTexture(IntPtr self, ref TextureDesc desc, IntPtr initial, out IntPtr texture);
    delegate void CopyRegion(IntPtr self, IntPtr dest, uint sub, uint x, uint y, uint z,
                             IntPtr src, uint srcSub, ref Box box);
    delegate int MapRead(IntPtr self, IntPtr resource, uint sub, uint type, uint flags, out Mapped mapped);
    delegate void UnmapRead(IntPtr self, IntPtr resource, uint sub);
    static T Slot<T>(IntPtr self, int slot) where T : class
    {
        return (T)(object)Marshal.GetDelegateForFunctionPointer(
            Marshal.ReadIntPtr(Marshal.ReadIntPtr(self), slot * IntPtr.Size), typeof(T));
    }
    IntPtr device, context, stage;
    CopyRegion copy;
    MapRead map;
    UnmapRead unmap;
    public IDirect3DDevice WinRT;
    public byte[] Pixels;
    int width;
    static Guid textureId = new Guid("6F15AAF2-D208-4E89-9AB4-489535D34F9C");
    static void Release(ref IntPtr p) { if (p != IntPtr.Zero) { Marshal.Release(p); p = IntPtr.Zero; } }

    public Gpu()
    {
        IntPtr dxgi=IntPtr.Zero, inspectable=IntPtr.Zero;
        try {
            uint level;
            Marshal.ThrowExceptionForHR(D3D11CreateDevice(IntPtr.Zero, 1, IntPtr.Zero, 0x20, // hardware, BGRA
                IntPtr.Zero, 0, 7, out device, out level, out context));
            Guid iid = new Guid("54EC77FA-1377-44E6-8C32-88FD5F44C84C");
            Marshal.ThrowExceptionForHR(Marshal.QueryInterface(device, ref iid, out dxgi));
            Marshal.ThrowExceptionForHR(CreateDirect3D11DeviceFromDXGIDevice(dxgi, out inspectable));
            WinRT = (IDirect3DDevice)Marshal.GetObjectForIUnknown(inspectable);
            copy = Slot<CopyRegion>(context, 46); // ID3D11DeviceContext::CopySubresourceRegion
            map = Slot<MapRead>(context, 14);
            unmap = Slot<UnmapRead>(context, 15);
        } catch { Dispose(); throw; }
        finally { Release(ref inspectable); Release(ref dxgi); }
    }
    public void Prepare(SizeInt32 size)
    {
        width = size.Width;
        Pixels = new byte[checked(width * size.Height * 4)];
        var desc = new TextureDesc { Width=(uint)width, Height=(uint)size.Height, MipLevels=1,
            ArraySize=1, Format=87, SampleCount=1, Usage=3, CPUAccessFlags=0x20000 }; // BGRA8, STAGING, READ
        Marshal.ThrowExceptionForHR(Slot<CreateTexture>(device, 5)(device, ref desc, IntPtr.Zero, out stage));
    }
    // Preserve screen-relative offsets; bytes outside these rects are not current.
    public void Read(IDirect3DSurface surface, IList<Rectangle> rects)
    {
        IntPtr src;
        ((IDirect3DDxgiInterfaceAccess)surface).GetInterface(ref textureId, out src);
        try {
            foreach (var r in rects) {
                Box box = new Box { Left=(uint)r.Left, Top=(uint)r.Top, Right=(uint)r.Right, Bottom=(uint)r.Bottom, Back=1 };
                copy(context, stage, 0, box.Left, box.Top, 0, src, 0, ref box);
            }
            Mapped m;
            Marshal.ThrowExceptionForHR(map(context, stage, 0, 1, 0, out m)); // D3D11_MAP_READ waits for GPU
            try {
                int pitch = checked((int)m.RowPitch);
                foreach (var r in rects) {
                    if (r.Width == width && pitch == width * 4) {
                        int offset = r.Top * pitch;
                        Marshal.Copy(IntPtr.Add(m.Data, offset), Pixels, offset, pitch * r.Height);
                    } else {
                        for (int y=r.Top; y<r.Bottom; ++y)
                            Marshal.Copy(IntPtr.Add(m.Data, y*pitch+r.X*4), Pixels, (y*width+r.X)*4, r.Width*4);
                    }
                }
            } finally { unmap(context, stage, 0); }
        } finally { Release(ref src); }
    }
    public void Dispose()
    {
        Release(ref stage);
        if (WinRT != null) { WinRT.Dispose(); WinRT=null; }
        Release(ref context); Release(ref device);
    }
}

sealed class Options
{
    public int Monitor, Seconds=10;
    public string Mode="none", Json;
    public bool Test;
    public const string Help = "WgcProbe.exe [--monitor N] [--seconds S] [--readback none|full|dirty] [--exclusion-test] [--json <file>]\n" +
        "Defaults: primary monitor (0), 10 seconds, no CPU readback. --help lists options.\n" +
        "Scroll the selected monitor manually during the timed run; no input is generated.\n" +
        "The optional red-window test runs separately. JSON contains metrics, never pixels.";
    public static Options Parse(string[] args)
    {
        var o=new Options();
        for (int i=0; i<args.Length; ++i) {
            string key=args[i];
            if (key=="--exclusion-test") { o.Test=true; continue; }
            if (++i==args.Length) throw new ArgumentException("Missing value for "+key);
            string value=args[i];
            switch(key) {
                case "--monitor": if (!int.TryParse(value, out o.Monitor) || o.Monitor<0) throw new ArgumentException("Invalid monitor index"); break;
                case "--seconds": if (!int.TryParse(value,out o.Seconds) || o.Seconds<1 || o.Seconds>3600) throw new ArgumentException("Seconds must be 1..3600"); break;
                case "--readback": if (value!="none" && value!="dirty" && value!="full") throw new ArgumentException("Invalid readback mode"); o.Mode=value; break;
                case "--json": o.Json=value; break;
                default: throw new ArgumentException("Unknown option: "+key);
            }
        }
        return o;
    }
}

// Exact union (overlap counts once), by sweeping vertical slabs of the clipped rects.
static class Regions
{
    public static long Area(List<Rectangle> rs)
    {
        if (rs.Count==0) return 0;
        if (rs.Count==1) return (long)rs[0].Width*rs[0].Height;
        int[] xs=rs.SelectMany(r => new[]{r.Left,r.Right}).Distinct().OrderBy(x=>x).ToArray();
        var byTop=rs.OrderBy(r=>r.Top).ToArray();
        long area=0;
        for (int i=1;i<xs.Length;++i) {
            int end=0, height=0;
            foreach (var r in byTop) {
                if (r.Left>=xs[i] || r.Right<=xs[i-1]) continue;
                height+=Math.Max(0,r.Bottom-Math.Max(end,r.Top));
                end=Math.Max(end,r.Bottom);
            }
            area+=(long)(xs[i]-xs[i-1])*height;
        }
        return area;
    }
}

sealed class Sample
{
    public double callbackMs {get;set;}
    public double renderMs {get;set;}
    public double? renderToCallbackMs {get;set;}
    public double workMs {get;set;}
    public int? dirtyCount {get;set;}
    public double? dirtyAreaShare {get;set;}
    public long bytesCopied {get;set;}
    public double? readbackMs {get;set;}
}

static class Capture
{
    const string SessionType="Windows.Graphics.Capture.GraphicsCaptureSession";
    const string FrameType="Windows.Graphics.Capture.Direct3D11CaptureFrame";
    public static double Ms(long qpc) { return qpc*(1000.0/Stopwatch.Frequency); }
    static void Setting(Fields f,string name,Func<object> set)
    {
        if (!ApiInformation.IsPropertyPresent(SessionType,name)) { f[name]="absent"; return; }
        try { f[name]=set(); }
        catch(Exception e) { f[name]="unavailable: "+e.Message; }
    }
    public static bool Configure(GraphicsCaptureSession s, Fields f)
    {
        Setting(f,"IsCursorCaptureEnabled",delegate {s.IsCursorCaptureEnabled=false;return s.IsCursorCaptureEnabled;});
        Setting(f,"IsBorderRequired",delegate {s.IsBorderRequired=false;return s.IsBorderRequired;});
        Setting(f,"DirtyRegionMode",delegate {s.DirtyRegionMode=GraphicsCaptureDirtyRegionMode.ReportOnly;return s.DirtyRegionMode.ToString();});
        Setting(f,"MinUpdateInterval",delegate {s.MinUpdateInterval=TimeSpan.Zero;return s.MinUpdateInterval.TotalMilliseconds;});
        bool regions=ApiInformation.IsPropertyPresent(FrameType,"DirtyRegions");
        f["DirtyRegions"]=regions?"present":"absent";
        return regions && object.Equals(f["DirtyRegionMode"],"ReportOnly");
    }

    // Only the pool worker touches the immediate context while a session is live.
    // Close outside the lock after fencing in-flight and late callback invocations.
    public static void Run(GraphicsCaptureItem item, Gpu gpu, SizeInt32 size, int seconds, bool single,
        Fields features, Action<Direct3D11CaptureFrame,long,long,bool> accept)
    {
        using (var pool=Direct3D11CaptureFramePool.CreateFreeThreaded(gpu.WinRT,DirectXPixelFormat.B8G8R8A8UIntNormalized,3,size))
        using (var session=pool.CreateCaptureSession(item))
        using (var wake=new ManualResetEvent(false)) {
            bool dirty=Configure(session,features), stopped=false;
            object gate=new object();
            Exception failure=null;
            long start=0, end=0;
            Windows.Foundation.TypedEventHandler<Direct3D11CaptureFramePool,object> callback=delegate(Direct3D11CaptureFramePool sender,object unused) {
                long arrival=Stopwatch.GetTimestamp();
                lock(gate) {
                    if (stopped || arrival>=end) return;
                    try {
                        using(var frame=sender.TryGetNextFrame()) {
                            if (frame==null) return;
                            if (frame.ContentSize.Width!=size.Width || frame.ContentSize.Height!=size.Height)
                                throw new InvalidOperationException("Monitor size changed; repeat with a stable display mode.");
                            accept(frame,arrival,start,dirty);
                        }
                        if (single) { stopped=true; wake.Set(); }
                    } catch(Exception e) { failure=e; stopped=true; wake.Set(); }
                }
            };
            pool.FrameArrived+=callback;
            try {
                start=Stopwatch.GetTimestamp();
                end=start+(long)seconds*Stopwatch.Frequency;
                session.StartCapture();
                wake.WaitOne((int)Math.Max(0,Math.Ceiling(Ms(end-Stopwatch.GetTimestamp()))));
            } finally {
                lock(gate) { stopped=true; }
                pool.FrameArrived-=callback;
            }
            if (failure!=null) throw new InvalidOperationException("Frame callback: "+failure.Message,failure);
        }
    }

    public static object Stats(IEnumerable<double> numbers)
    {
        double[] a=numbers.OrderBy(x=>x).ToArray();
        Func<double,double?> q=p=>a.Length==0?(double?)null:a[(int)Math.Ceiling(a.Length*p)-1];
        return new {n=a.Length,p50=q(.5),p95=q(.95),max=q(1)};
    }
    static IEnumerable<double> Intervals(IEnumerable<double> seq)
    {
        double? prev=null;
        foreach(double x in seq) { if(prev.HasValue) yield return x-prev.Value; prev=x; }
    }
    public static void Measure(Options o, GraphicsCaptureItem item,Gpu gpu,SizeInt32 size, Fields report)
    {
        var features=new Fields();
        report["features"]=features;
        var samples=new List<Sample>();
        var bounds=new Rectangle(0,0,size.Width,size.Height);
        var full=new[]{bounds};
        var rects=new List<Rectangle>();
        Run(item,gpu,size,o.Seconds,false,features,delegate(Direct3D11CaptureFrame frame,long arrival,long start,bool dirty) {
            double rendered=frame.SystemRelativeTime.TotalMilliseconds;
            var s=new Sample {callbackMs=Ms(arrival-start),renderMs=rendered-Ms(start)};
            double age=s.callbackMs-s.renderMs;
            if (Stopwatch.IsHighResolution && rendered>0 && age>=0) s.renderToCallbackMs=age;
            rects.Clear();
            if (dirty) {
                var reported=frame.DirtyRegions;
                s.dirtyCount=reported.Count;
                foreach(var r in reported) {
                    var clip=Rectangle.Intersect(bounds,new Rectangle(r.X,r.Y,r.Width,r.Height));
                    if (clip.Width>0 && clip.Height>0) rects.Add(clip);
                }
                s.dirtyAreaShare=Regions.Area(rects)/((double)size.Width*size.Height);
            }
            IList<Rectangle> read=o.Mode=="full"?(IList<Rectangle>)full:o.Mode=="dirty" && dirty?rects:null;
            if (read!=null) {
                long t=Stopwatch.GetTimestamp();
                if (read.Count!=0) gpu.Read(frame.Surface,read);
                s.readbackMs=Ms(Stopwatch.GetTimestamp()-t);
                foreach(var r in read) s.bytesCopied+=(long)r.Width*r.Height*4;
            }
            s.workMs=Ms(Stopwatch.GetTimestamp()-arrival);
            samples.Add(s);
        });
        report["framesReceived"]=samples.Count;
        report["receivedFps"]=samples.Count/(double)o.Seconds;
        report["callbackIntervalMs"]=Stats(Intervals(samples.Select(s=>s.callbackMs)));
        report["renderIntervalMs"]=Stats(Intervals(samples.Select(s=>s.renderMs)));
        report["renderToCallbackMs"]=Stats(samples.Where(s=>s.renderToCallbackMs.HasValue).Select(s=>s.renderToCallbackMs.Value));
        report["callbackWorkMs"]=Stats(samples.Select(s=>s.workMs));
        report["dirtyCount"]=Stats(samples.Where(s=>s.dirtyCount.HasValue).Select(s=>(double)s.dirtyCount.Value));
        report["dirtyAreaShare"]=Stats(samples.Where(s=>s.dirtyAreaShare.HasValue).Select(s=>s.dirtyAreaShare.Value));
        report["readbackMs"]=Stats(samples.Where(s=>s.readbackMs.HasValue).Select(s=>s.readbackMs.Value));
        report["nonemptyReadbackMs"]=Stats(samples.Where(s=>s.bytesCopied>0).Select(s=>s.readbackMs.Value));
        report["samples"]=samples;
        if (samples.Count==0) throw new InvalidOperationException("No WGC frames received during the measurement window.");
        if (o.Mode=="dirty" && !samples[0].dirtyCount.HasValue)
            throw new NotSupportedException("Dirty-region reporting unavailable; no full-frame fallback was measured.");
    }
}

static class Exclusion
{
    sealed class Swatch : Form
    {
        protected override bool ShowWithoutActivation { get { return true; } }
        protected override CreateParams CreateParams {
            get { var p=base.CreateParams; p.ExStyle|=0x08000000; return p; } // WS_EX_NOACTIVATE
        }
    }
    [DllImport("user32", SetLastError=true)] static extern bool SetWindowDisplayAffinity(IntPtr hwnd,uint affinity);
    [DllImport("dwmapi")] static extern int DwmFlush();

    static double Snapshot(GraphicsCaptureItem item,Gpu gpu,SizeInt32 size,Rectangle r)
    {
        double? share=null;
        Capture.Run(item,gpu,size,3,true,new Fields(),delegate(Direct3D11CaptureFrame frame,long arrival,long start,bool dirty) {
            gpu.Read(frame.Surface,new[]{r});
            int red=0;
            for (int y=r.Top;y<r.Bottom;++y)
                for (int x=r.Left;x<r.Right;++x) {
                    int i=(y*size.Width+x)*4;
                    if (gpu.Pixels[i+2]>=160 && gpu.Pixels[i+2]-gpu.Pixels[i+1]>=64 && gpu.Pixels[i+2]-gpu.Pixels[i]>=64) ++red;
                }
            share=red/(double)(r.Width*r.Height);
        });
        if (!share.HasValue) throw new TimeoutException("No fresh frame for the exclusion test.");
        return share.Value;
    }
    public static bool Test(Display display,GraphicsCaptureItem item,Gpu gpu,SizeInt32 size,Fields result)
    {
        result["status"]="INCONCLUSIVE";
        if (display.Bounds.Size!=new Size(size.Width,size.Height))
            throw new InvalidOperationException("Monitor and capture coordinates disagree.");
        Swatch form=null;
        Rectangle r=Rectangle.Empty;
        Exception uiError=null;
        using (var ready=new ManualResetEvent(false)) {
            var ui=new Thread(delegate() {
                try {
                    using (form=new Swatch { StartPosition=FormStartPosition.Manual, FormBorderStyle=FormBorderStyle.None,
                        AutoScaleMode=AutoScaleMode.None, ShowInTaskbar=false, TopMost=true, BackColor=Color.Red,
                        ClientSize=new Size(128,96), Location=new Point(display.Bounds.Left+size.Width/2-64,
                                                                      display.Bounds.Top+size.Height/2-48) }) {
                        form.Shown+=delegate {
                            form.Refresh();
                            r=form.RectangleToScreen(form.ClientRectangle);
                            r.Offset(-display.Bounds.X,-display.Bounds.Y);
                            r.Inflate(-8,-8); // avoid rounded corners and DWM edges
                            ready.Set();
                        };
                        Application.Run(form);
                    }
                } catch(Exception e) { uiError=e; ready.Set(); }
            });
            ui.IsBackground=true; ui.SetApartmentState(ApartmentState.STA); ui.Start();
            try {
                ready.WaitOne();
                if (uiError!=null) throw uiError;
                if (r.Width<=0 || r.Height<=0 || !new Rectangle(0,0,size.Width,size.Height).Contains(r))
                    throw new InvalidOperationException("Test swatch outside the capture.");
                result["rectPx"]=new[]{r.X,r.Y,r.Width,r.Height};
                Marshal.ThrowExceptionForHR(DwmFlush());
                double visible=Snapshot(item,gpu,size,r);
                result["controlRedShare"]=visible;
                if (visible<0.90) throw new InvalidOperationException("Visible red control not verified; no exclusion verdict.");
                form.Invoke((Action)delegate {
                    if (!SetWindowDisplayAffinity(form.Handle,0x11)) throw new Win32Exception();
                    Marshal.ThrowExceptionForHR(DwmFlush());
                });
                double excluded=Snapshot(item,gpu,size,r);
                result["excludedRedShare"]=excluded;
                bool pass=excluded<0.10;
                result["status"]=pass?"PASS":"FAIL";
                return pass;
            } finally {
                if (form!=null && form.IsHandleCreated && !form.IsDisposed) form.Invoke((Action)form.Close);
                ui.Join();
            }
        }
    }
}

static class Program
{
    [MTAThread]
    static int Main(string[] args)
    {
        if (args.Contains("--help")) { Console.WriteLine(Options.Help); return 0; }
        Options o;
        try { o=Options.Parse(args); }
        catch(ArgumentException e) { Console.Error.WriteLine(e.Message+"\n"+Options.Help); return 2; }
        var result=new Fields { {"monitor",o.Monitor},{"seconds",o.Seconds},{"readback",o.Mode} };
        if (o.Test) result["exclusion"]=new Fields {{"status","NOT_RUN"}};
        int code=0;
        try {
            if (!Display.SetProcessDpiAwarenessContext(new IntPtr(-4))) throw new Win32Exception();
            var displays=Display.All();
            result["monitorCount"]=displays.Count;
            if (o.Monitor>=displays.Count) throw new InvalidOperationException("Monitor not available on this desktop.");
            var d=displays[o.Monitor];
            result["originPx"]=new[]{d.Bounds.X,d.Bounds.Y};
            if (!GraphicsCaptureSession.IsSupported()) throw new NotSupportedException("GraphicsCaptureSession.IsSupported() returned false.");
            if (!ApiInformation.IsMethodPresent("Windows.Graphics.Capture.Direct3D11CaptureFramePool","CreateFreeThreaded"))
                throw new NotSupportedException("CreateFreeThreaded absent.");
            var item=d.Item();
            var size=item.Size;
            result["width"]=size.Width; result["height"]=size.Height;
            using (var gpu=new Gpu()) {
                if (o.Mode!="none" || o.Test) gpu.Prepare(size);
                Capture.Measure(o,item,gpu,size,result);
                if (o.Test && !Exclusion.Test(d,item,gpu,size,(Fields)result["exclusion"])) code=1;
            }
        } catch(Exception e) {
            result["error"]=e.GetBaseException().GetType().Name+": "+e.GetBaseException().Message;
            result["hresult"]="0x"+e.GetBaseException().HResult.ToString("X8");
            Console.Error.WriteLine(e.ToString()); code=1;
        }
        var serializer=new JavaScriptSerializer {MaxJsonLength=int.MaxValue};
        if (o.Json!=null) {
            try { File.WriteAllText(o.Json,serializer.Serialize(result)); }
            catch(Exception e) { Console.Error.WriteLine("Writing JSON: "+e.Message); code=1; }
        }
        // Keep the terminal summary compact. The optional JSON file includes every frame.
        result.Remove("samples");
        Console.WriteLine(serializer.Serialize(result));
        return code;
    }
}
