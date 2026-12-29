using System.Runtime.InteropServices;
using XtuNetGuard.Core.Protocol;

namespace XtuNetGuard.App.Services;

public sealed record SrumProfileUsage(
    string ProfileName,
    bool IsWlan,
    long BytesReceived,
    long BytesSent
);

public sealed record SrumCampusMonthlyResult(
    bool Ok,
    string MonthKey,
    long MonthRxBytes,
    long MonthTxBytes,
    int MatchedProfileCount,
    string MatchedProfilesSummary
);

/// <summary>
/// Zero-dependency Windows 10/11 SRUM (System Resource Usage Monitor) traffic reader via direct WinRT COM.
/// Queries `Windows.Networking.Connectivity.NetworkInformation.GetConnectionProfiles()` ->
/// `IConnectionProfile2.GetNetworkUsageAsync(startOfMonth, now, Total, DoNotCare)`:
/// - Exact same per-SSID monthly data as Windows Settings -> Data Usage
/// - Zero Admin permission, zero Location permission, zero external WinRT SDK DLL bloat
/// - Automatically separates XTU-STUDENT / XTU-FREE from phone hotspots &amp; home Wi-Fi
/// - Properly balances RoInitialize/RoUninitialize and cancels timed-out async ops before Close()
/// </summary>
public static unsafe class WindowsSrumTrafficReader
{
    private static readonly Guid IID_INetworkInformationStatics = new("5074F851-950D-4165-9C15-365619481EEA");
    private static readonly Guid IID_IConnectionProfile2 = new("E2045145-4C9F-400C-9150-7EC7D6E2888A");
    private static readonly Guid IID_IAsyncInfo = new("00000036-0000-0000-C000-000000000046");

    [DllImport("combase.dll", PreserveSig = true)]
    private static extern int RoInitialize(int initType);

    [DllImport("combase.dll", PreserveSig = true)]
    private static extern void RoUninitialize();

    [DllImport("combase.dll", PreserveSig = true)]
    private static extern int WindowsCreateString([MarshalAs(UnmanagedType.LPWStr)] string sourceString, int length, out IntPtr hstring);

    [DllImport("combase.dll", PreserveSig = true)]
    private static extern int WindowsDeleteString(IntPtr hstring);

    [DllImport("combase.dll", PreserveSig = true)]
    private static extern IntPtr WindowsGetStringRawBuffer(IntPtr hstring, out uint length);

    [DllImport("combase.dll", PreserveSig = true)]
    private static extern int RoGetActivationFactory(IntPtr activatableClassId, ref Guid iid, out IntPtr factory);

    [StructLayout(LayoutKind.Sequential)]
    private struct WinRtDateTime
    {
        public long UniversalTime; // 100ns ticks since 1601-01-01 UTC (DateTimeOffset.ToFileTime())
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NetworkUsageStates
    {
        public int Roaming; // TriStates: DoNotCare=0, No=1, Yes=2
        public int Shared;
    }

    private static string HStringToManaged(IntPtr hstr)
    {
        if (hstr == IntPtr.Zero) return "";
        var ptr = WindowsGetStringRawBuffer(hstr, out var len);
        return ptr == IntPtr.Zero || len == 0 ? "" : Marshal.PtrToStringUni(ptr, (int)len) ?? "";
    }

    private static void Release(IntPtr p)
    {
        if (p != IntPtr.Zero) Marshal.Release(p);
    }

    /// <summary>
    /// Queries Windows SRUM for all profiles matching XTU campus Wi-Fi (`XTU-*`, `eduroam`)
    /// plus any caller-verified wired campus Ethernet profile names for the current calendar month.
    /// Must be called on a background MTA/thread-pool thread (never the WPF STA UI thread).
    /// </summary>
    public static SrumCampusMonthlyResult QueryCurrentMonthCampusUsage(IReadOnlyCollection<string>? campusWiredProfiles = null)
    {
        var now = DateTimeOffset.Now;
        var monthKey = now.ToString("yyyy-MM");
        try
        {
            var startOfMonth = new DateTimeOffset(now.Year, now.Month, 1, 0, 0, 0, now.Offset);
            var wiredSet = new HashSet<string>(campusWiredProfiles ?? [], StringComparer.OrdinalIgnoreCase);
            var profiles = QueryMatchingProfiles(startOfMonth, now, wiredSet);
            if (profiles is null || profiles.Count == 0)
                return new SrumCampusMonthlyResult(false, monthKey, 0, 0, 0, "");

            long totalRx = 0, totalTx = 0;
            var matchedNames = new List<string>();
            foreach (var p in profiles)
            {
                totalRx += Math.Max(0L, p.BytesReceived);
                totalTx += Math.Max(0L, p.BytesSent);
                if (!string.IsNullOrWhiteSpace(p.ProfileName) && !matchedNames.Contains(p.ProfileName, StringComparer.OrdinalIgnoreCase))
                    matchedNames.Add(p.ProfileName);
            }

            if (matchedNames.Count == 0)
                return new SrumCampusMonthlyResult(false, monthKey, 0, 0, 0, "");

            return new SrumCampusMonthlyResult(
                Ok: true,
                MonthKey: monthKey,
                MonthRxBytes: totalRx,
                MonthTxBytes: totalTx,
                MatchedProfileCount: matchedNames.Count,
                MatchedProfilesSummary: string.Join(" + ", matchedNames)
            );
        }
        catch
        {
            return new SrumCampusMonthlyResult(false, monthKey, 0, 0, 0, "");
        }
    }

    private static List<SrumProfileUsage>? QueryMatchingProfiles(
        DateTimeOffset start, DateTimeOffset end, HashSet<string> wiredSet)
    {
        // Only call RoUninitialize if RoInitialize succeeded (S_OK=0 or S_FALSE=1); never on RPC_E_CHANGED_MODE (<0)
        int roHr = RoInitialize(1); // RO_INIT_MULTITHREADED
        bool shouldUninit = roHr >= 0;

        try
        {
            IntPtr hClass = IntPtr.Zero, factory = IntPtr.Zero, vecPtr = IntPtr.Zero;
            try
            {
                const string cls = "Windows.Networking.Connectivity.NetworkInformation";
                if (WindowsCreateString(cls, cls.Length, out hClass) < 0) return null;
                var iid = IID_INetworkInformationStatics;
                if (RoGetActivationFactory(hClass, ref iid, out factory) < 0 || factory == IntPtr.Zero) return null;

                // INetworkInformationStatics::GetConnectionProfiles (slot 6)
                var getProfiles = (delegate* unmanaged[Stdcall]<IntPtr, out IntPtr, int>)(*(IntPtr**)factory)[6];
                if (getProfiles(factory, out vecPtr) < 0 || vecPtr == IntPtr.Zero) return null;

                var vecVtbl = *(IntPtr**)vecPtr;
                var getAt = (delegate* unmanaged[Stdcall]<IntPtr, uint, out IntPtr, int>)vecVtbl[6];
                var getSize = (delegate* unmanaged[Stdcall]<IntPtr, out uint, int>)vecVtbl[7];
                if (getSize(vecPtr, out var count) < 0) return null;

                var results = new List<SrumProfileUsage>();
                var startDt = new WinRtDateTime { UniversalTime = start.ToFileTime() };
                var endDt = new WinRtDateTime { UniversalTime = end.ToFileTime() };
                var states = new NetworkUsageStates { Roaming = 0, Shared = 0 }; // DoNotCare

                for (uint i = 0; i < count; i++)
                {
                    IntPtr profPtr = IntPtr.Zero, prof2Ptr = IntPtr.Zero, asyncOp = IntPtr.Zero, asyncInfo = IntPtr.Zero, usageVec = IntPtr.Zero;
                    try
                    {
                        if (getAt(vecPtr, i, out profPtr) < 0 || profPtr == IntPtr.Zero) continue;

                        // IConnectionProfile::get_ProfileName (slot 6)
                        var profVtbl = *(IntPtr**)profPtr;
                        var getName = (delegate* unmanaged[Stdcall]<IntPtr, out IntPtr, int>)profVtbl[6];
                        string name = "";
                        if (getName(profPtr, out var hName) >= 0 && hName != IntPtr.Zero)
                        {
                            name = HStringToManaged(hName).Trim();
                            WindowsDeleteString(hName);
                        }

                        var iid2 = IID_IConnectionProfile2;
                        if (Marshal.QueryInterface(profPtr, ref iid2, out prof2Ptr) < 0 || prof2Ptr == IntPtr.Zero) continue;

                        var p2Vtbl = *(IntPtr**)prof2Ptr;
                        // IConnectionProfile2::get_IsWlanConnectionProfile (slot 7)
                        var getIsWlan = (delegate* unmanaged[Stdcall]<IntPtr, out byte, int>)p2Vtbl[7];
                        byte isWlan = 0;
                        getIsWlan(prof2Ptr, out isWlan);

                        // Pre-filter BOTH WLAN and non-WLAN profiles before issuing any async SRUM RPC
                        bool wantProfile = PortalClient.IsXtuProfileName(name) ||
                                           (isWlan == 0 && !string.IsNullOrWhiteSpace(name) && wiredSet.Contains(name));
                        if (!wantProfile) continue;

                        // IConnectionProfile2::GetNetworkUsageAsync (slot 13), DataUsageGranularity.Total = 3
                        var getUsageAsync = (delegate* unmanaged[Stdcall]<IntPtr, WinRtDateTime, WinRtDateTime, int, NetworkUsageStates, out IntPtr, int>)p2Vtbl[13];
                        if (getUsageAsync(prof2Ptr, startDt, endDt, 3, states, out asyncOp) < 0 || asyncOp == IntPtr.Zero) continue;

                        var iidInfo = IID_IAsyncInfo;
                        if (Marshal.QueryInterface(asyncOp, ref iidInfo, out asyncInfo) < 0 || asyncInfo == IntPtr.Zero) continue;

                        var infoVtbl = *(IntPtr**)asyncInfo;
                        var getStatus = (delegate* unmanaged[Stdcall]<IntPtr, out int, int>)infoVtbl[7];
                        var cancelAsync = (delegate* unmanaged[Stdcall]<IntPtr, int>)infoVtbl[9];
                        var closeAsync = (delegate* unmanaged[Stdcall]<IntPtr, int>)infoVtbl[10];

                        int status = 0; // Started=0, Completed=1, Canceled=2, Error=3
                        for (int wait = 0; wait < 200; wait++)
                        {
                            if (getStatus(asyncInfo, out status) < 0 || status != 0) break;
                            Thread.Sleep(15);
                        }

                        if (status == 0)
                        {
                            // Per WinRT IAsyncInfo contract, Cancel() before Close() if still Started
                            cancelAsync(asyncInfo);
                            for (int cw = 0; cw < 20; cw++)
                            {
                                if (getStatus(asyncInfo, out status) < 0 || status != 0) break;
                                Thread.Sleep(10);
                            }
                        }

                        if (status != 1)
                        {
                            if (status != 0) closeAsync(asyncInfo);
                            continue;
                        }

                        // IAsyncOperation<IVectorView<NetworkUsage>>::GetResults (slot 8)
                        var opVtbl = *(IntPtr**)asyncOp;
                        var getResults = (delegate* unmanaged[Stdcall]<IntPtr, out IntPtr, int>)opVtbl[8];
                        if (getResults(asyncOp, out usageVec) < 0 || usageVec == IntPtr.Zero)
                        {
                            closeAsync(asyncInfo);
                            continue;
                        }
                        closeAsync(asyncInfo);

                        var uVecVtbl = *(IntPtr**)usageVec;
                        var uGetAt = (delegate* unmanaged[Stdcall]<IntPtr, uint, out IntPtr, int>)uVecVtbl[6];
                        var uGetSize = (delegate* unmanaged[Stdcall]<IntPtr, out uint, int>)uVecVtbl[7];
                        if (uGetSize(usageVec, out var uCount) < 0) continue;

                        long rx = 0, tx = 0;
                        for (uint j = 0; j < uCount; j++)
                        {
                            IntPtr uPtr = IntPtr.Zero;
                            try
                            {
                                if (uGetAt(usageVec, j, out uPtr) < 0 || uPtr == IntPtr.Zero) continue;
                                // INetworkUsage: slot 6 = get_BytesSent, slot 7 = get_BytesReceived
                                var uVtbl = *(IntPtr**)uPtr;
                                var getSent = (delegate* unmanaged[Stdcall]<IntPtr, out ulong, int>)uVtbl[6];
                                var getRecv = (delegate* unmanaged[Stdcall]<IntPtr, out ulong, int>)uVtbl[7];
                                if (getSent(uPtr, out var s) >= 0) tx += (long)s;
                                if (getRecv(uPtr, out var r) >= 0) rx += (long)r;
                            }
                            finally { Release(uPtr); }
                        }

                        results.Add(new SrumProfileUsage(name, isWlan != 0, rx, tx));
                    }
                    finally
                    {
                        Release(usageVec);
                        Release(asyncInfo);
                        Release(asyncOp);
                        Release(prof2Ptr);
                        Release(profPtr);
                    }
                }
                return results;
            }
            finally
            {
                Release(vecPtr);
                Release(factory);
                if (hClass != IntPtr.Zero) WindowsDeleteString(hClass);
            }
        }
        finally
        {
            if (shouldUninit) RoUninitialize();
        }
    }
}
