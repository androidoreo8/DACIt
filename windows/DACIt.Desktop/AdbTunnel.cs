using System;
using System.Diagnostics;
using System.IO;
using System.Text;

namespace DACIt.Desktop;

/// <summary>
/// Manages USB ADB port-tunneling between Windows PC and Android over TCP loopback (127.0.0.1).
/// - Reverse: PC -> Android speaker (:7345) and control (:7347)
/// - Forward: Android mic uplink -> PC (:7348)
/// </summary>
public static class AdbTunnel
{
    public static string? FindAdbExecutable()
    {
        try
        {
            var localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            var candidates = new[]
            {
                Path.Combine(localAppData, "Android", "Sdk", "platform-tools", "adb.exe"),
                Path.Combine(AppContext.BaseDirectory, "adb.exe"),
                @"C:\platform-tools\adb.exe",
                "adb"
            };
            foreach (var c in candidates)
            {
                if (c == "adb" || File.Exists(c))
                {
                    if (TryRun(c, "version", out _, out _)) return c;
                }
            }
        }
        catch { }
        return null;
    }

    public static (bool Ok, string Message) SetupTunnel()
    {
        var adb = FindAdbExecutable();
        if (adb == null)
        {
            return (false, "ADB not found. Install Android Platform-Tools or add adb.exe to PATH.");
        }

        if (!TryRun(adb, "devices", out var devsOut, out var devsErr))
        {
            return (false, $"adb devices failed: {devsErr}");
        }
        if (!HasOnlineDevice(devsOut))
        {
            return (false, "No authorized Android device detected. Enable USB debugging and accept the prompt.");
        }

        if (!TryRun(adb, $"reverse tcp:{Protocol.Port} tcp:{Protocol.Port}", out _, out var e1))
            return (false, $"adb reverse {Protocol.Port} failed: {e1}");
        if (!TryRun(adb, $"reverse tcp:{Protocol.CmdPort} tcp:{Protocol.CmdPort}", out _, out var e2))
            return (false, $"adb reverse {Protocol.CmdPort} failed: {e2}");
        if (!TryRun(adb, $"forward tcp:{Protocol.MicPort} tcp:{Protocol.MicPort}", out _, out var e3))
            return (false, $"adb forward {Protocol.MicPort} failed: {e3}");

        return (true, $"ADB Tunnel ready: reverse :{Protocol.Port}/:{Protocol.CmdPort}, forward :{Protocol.MicPort} (use 127.0.0.1).");
    }

    public static (bool Ok, string Message) RemoveTunnel()
    {
        var adb = FindAdbExecutable();
        if (adb == null) return (false, "ADB not found.");
        TryRun(adb, $"reverse --remove tcp:{Protocol.Port}", out _, out _);
        TryRun(adb, $"reverse --remove tcp:{Protocol.CmdPort}", out _, out _);
        TryRun(adb, $"forward --remove tcp:{Protocol.MicPort}", out _, out _);
        return (true, "ADB Tunnel rules removed.");
    }

    private static bool HasOnlineDevice(string output)
    {
        foreach (var raw in output.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries))
        {
            var line = raw.Trim();
            if (line.StartsWith("List of devices", StringComparison.OrdinalIgnoreCase)) continue;
            if (line.EndsWith("\tdevice", StringComparison.OrdinalIgnoreCase) || line.Contains(" device"))
                return true;
        }
        return false;
    }

    private static bool TryRun(string exe, string args, out string stdout, out string stderr)
    {
        stdout = "";
        stderr = "";
        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = exe,
                Arguments = args,
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8
            };
            using var proc = Process.Start(psi);
            if (proc == null) return false;
            stdout = proc.StandardOutput.ReadToEnd();
            stderr = proc.StandardError.ReadToEnd();
            if (!proc.WaitForExit(5000))
            {
                try { proc.Kill(); } catch { }
                stderr = "Timed out waiting for adb.";
                return false;
            }
            return proc.ExitCode == 0;
        }
        catch (Exception ex)
        {
            stderr = ex.Message;
            return false;
        }
    }
}
