using System;
using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Windows.Forms;

namespace DACIt.Desktop;

internal static class Program
{
    [STAThread]
    private static void Main(string[] args)
    {
        WasapiEngine.EnsureComSta();
        if (args.Length > 0)
        {
            RunHeadless(args);
            return;
        }
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.SetHighDpiMode(HighDpiMode.SystemAware);
        Application.Run(new MainForm());
    }

    private static void RunHeadless(string[] args)
    {
        string mode = "receive";
        string transport = "net-tcp";
        string target = "127.0.0.1";
        int rate = 48000;
        int bits = 24;
        bool exclusive = false;
        bool obsMixer = false;
        bool matchDac = true;

        for (int i = 0; i < args.Length; i++)
        {
            switch (args[i])
            {
                case "--mode" when i + 1 < args.Length: mode = args[++i]; break;
                case "--transport" when i + 1 < args.Length: transport = args[++i]; break;
                case "--target" when i + 1 < args.Length: target = args[++i]; break;
                case "--rate" when i + 1 < args.Length && int.TryParse(args[++i], out int r): rate = r; break;
                case "--bits" when i + 1 < args.Length && int.TryParse(args[++i], out int b): bits = b; break;
                case "--exclusive": exclusive = true; break;
                case "--obs-mixer": obsMixer = true; break;
                case "--no-match-dac": matchDac = false; break;
            }
        }

        using var engine = new DacItDesktopEngine();
        engine.Log += msg => Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] {msg}");

        if (mode.Equals("send", StringComparison.OrdinalIgnoreCase))
        {
            engine.StartSender(null, transport, target, 0, rate, bits, matchDac);
        }
        else
        {
            string? rxDevId = null;
            if (obsMixer)
            {
                var cable = WasapiEngine.ListRenderEndpoints()
                    .FirstOrDefault(e => e.FriendlyName.Contains("CABLE", StringComparison.OrdinalIgnoreCase)
                                      || e.FriendlyName.Contains("OBS", StringComparison.OrdinalIgnoreCase)
                                      || e.FriendlyName.Contains("Virtual", StringComparison.OrdinalIgnoreCase));
                rxDevId = cable?.Id;
            }
            engine.StartReceiver(rxDevId, exclusive);
        }

        Console.WriteLine("DACIt.Desktop running. Press Ctrl+C to stop.");
        var wait = new ManualResetEventSlim(false);
        Console.CancelKeyPress += (_, e) => { e.Cancel = true; wait.Set(); };
        wait.Wait();
        engine.StopAll();
    }
}

internal sealed class MainForm : Form
{
    private readonly DacItDesktopEngine _engine = new();
    private readonly ComboBox _txTopologyCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly ComboBox _txCaptureCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly ComboBox _txPeerCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly TextBox _txHostBox = new() { Text = "192.168.1.100" };
    private readonly ComboBox _txBtCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly ComboBox _txRateCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly ComboBox _txBitsCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly CheckBox _txMatchRateChk = new() { Text = "Match Receiver max DAC sample rate", Checked = true, AutoSize = true };
    private readonly Button _txScanBtn = new() { Text = "Scan mDNS / LAN" };
    private readonly Button _txStartBtn = new() { Text = "Start PC Sender" };

    private readonly ComboBox _rxOutCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly CheckBox _rxExclusiveChk = new() { Text = "WASAPI Exclusive (Bit-Exact)", Checked = false, AutoSize = true };
    private readonly Button _rxObsPresetBtn = new() { Text = "OBS / USB Tether Mixer Preset" };
    private readonly TrackBar _rxVolBar = new() { Minimum = 0, Maximum = 100, Value = 100, TickStyle = TickStyle.None };
    private readonly Label _rxVolLbl = new() { Text = "100%", AutoSize = true };
    private readonly Button _rxStartBtn = new() { Text = "Start PC Receiver (LAN + USB Tether + BT SPP)" };
    private readonly Label _rxNowPlayingLbl = new() { Text = "No active stream", AutoSize = true };

    private readonly Label _ipBannerLbl = new() { AutoSize = true };
    private readonly ComboBox _latencyCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList, Width = 140 };
    private readonly Button _adbSetupBtn = new() { Text = "Setup ADB Tunnel" };
    private readonly Button _adbRemoveBtn = new() { Text = "Remove ADB" };
    private readonly Button _duplexBtn = new() { Text = "Start Two-Way Duplex" };
    private readonly ComboBox _micOutCombo = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly CheckBox _micMuteChk = new() { Text = "Mute Mic", AutoSize = true };
    private readonly TrackBar _micGainBar = new() { Minimum = 0, Maximum = 200, Value = 100, TickStyle = TickStyle.None };
    private readonly Label _micGainLbl = new() { Text = "100%", AutoSize = true };
    private readonly Button _micStartBtn = new() { Text = "Start Mic RX (:7348)" };
    private readonly Label _telemetryLbl = new() { Text = "RTT —  |  Jitter —  |  Buf —  |  Loss 0.0%  |  PLC 0  |  Reord 0", AutoSize = true };
    private readonly Label _peerCapLbl = new() { Text = "Receiver Caps: unknown (scan or connect)", AutoSize = true };
    private readonly ListBox _logBox = new();

    private readonly List<AudioEndpointInfo> _endpoints = new();
    private readonly List<DiscoveredPeer> _peers = new();
    private readonly List<BluetoothDeviceItem> _btDevices = new();

    public MainForm()
    {
        Text = "DACIt V6 — Windows Audio Bridge, Duplex Relay & Mic Receiver";
        Size = new Size(980, 820);
        MinimumSize = new Size(880, 720);
        BackColor = Color.FromArgb(11, 14, 20);
        ForeColor = Color.FromArgb(236, 240, 248);
        Font = new Font("Segoe UI", 9.5f);

        BuildLayout();
        WireEvents();
        RefreshDevicesAndIps();
    }

    private void BuildLayout()
    {
        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            Padding = new Padding(14),
            ColumnCount = 2,
            RowCount = 3
        };
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 68f));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 32f));

        // Top banner
        var topPanel = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = true,
            Padding = new Padding(8),
            BackColor = Color.FromArgb(22, 28, 39)
        };
        var titleLbl = new Label
        {
            Text = "DACIt V6 Windows Suite",
            Font = new Font("Segoe UI", 13f, FontStyle.Bold),
            ForeColor = Color.FromArgb(127, 162, 255),
            AutoSize = true,
            Margin = new Padding(4, 2, 12, 2)
        };
        _ipBannerLbl.ForeColor = Color.FromArgb(74, 217, 184);
        _ipBannerLbl.Margin = new Padding(4, 6, 12, 2);
        _latencyCombo.Items.AddRange(new object[] { "Ultra-Low (15ms)", "Auto Adaptive", "Safe (40ms)" });
        _latencyCombo.SelectedIndex = 1;
        StyleInput(_latencyCombo);
        var refreshBtn = StyleButton(new Button { Text = "Refresh Devices" });
        refreshBtn.Click += (_, _) => RefreshDevicesAndIps();
        StyleButton(_adbSetupBtn);
        StyleButton(_adbRemoveBtn);
        StylePrimaryButton(_duplexBtn);
        _telemetryLbl.ForeColor = Color.FromArgb(243, 181, 98);
        _telemetryLbl.Margin = new Padding(6, 6, 6, 2);
        topPanel.Controls.AddRange(new Control[] { titleLbl, _ipBannerLbl, _latencyCombo, _adbSetupBtn, _adbRemoveBtn, _duplexBtn, refreshBtn, _telemetryLbl });
        root.Controls.Add(topPanel, 0, 0);
        root.SetColumnSpan(topPanel, 2);

        // Left Card: PC -> Android (Topologies 1, 2, 3)
        var txGroup = MakeCard("PC Sender (Topologies 1–3: PC -> Android RX / USB Bridge)");
        var txTbl = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 10, Padding = new Padding(8) };
        txTbl.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 130));
        txTbl.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        _txTopologyCombo.Items.AddRange(new object[]
        {
            "1. Network TCP (PC -> Android RX / Bridge)",
            "1b. Network UDP Low-Latency (PC -> Android)",
            "2. USB AOA Cable (PC -> Android Receiver USB)",
            "3. USB AOA Bridge (PC -> Android Sender -> Wireless/BT)",
            "4. Bluetooth SPP (PC -> Android RFCOMM)"
        });
        _txTopologyCombo.SelectedIndex = 0;

        _txRateCombo.Items.AddRange(new object[] { 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000 });
        _txRateCombo.SelectedItem = 96000;

        _txBitsCombo.Items.AddRange(new object[] { "16-bit PCM", "24-bit PCM", "32-bit Float" });
        _txBitsCombo.SelectedIndex = 1;

        StyleInput(_txTopologyCombo);
        StyleInput(_txCaptureCombo);
        StyleInput(_txPeerCombo);
        StyleInput(_txHostBox);
        StyleInput(_txBtCombo);
        StyleInput(_txRateCombo);
        StyleInput(_txBitsCombo);
        StyleButton(_txScanBtn);
        StylePrimaryButton(_txStartBtn);

        AddRow(txTbl, 0, "Topology", _txTopologyCombo);
        AddRow(txTbl, 1, "Loopback Source", _txCaptureCombo);
        AddRow(txTbl, 2, "Discovered RX", _txPeerCombo);
        AddRow(txTbl, 3, "Target IP", _txHostBox);
        AddRow(txTbl, 4, "Bluetooth Peer", _txBtCombo);
        AddRow(txTbl, 5, "Sample Rate (Hz)", _txRateCombo);
        AddRow(txTbl, 6, "Bit Depth", _txBitsCombo);

        txTbl.Controls.Add(_txMatchRateChk, 0, 7);
        txTbl.SetColumnSpan(_txMatchRateChk, 2);

        _peerCapLbl.ForeColor = Color.FromArgb(180, 190, 210);
        txTbl.Controls.Add(_peerCapLbl, 0, 8);
        txTbl.SetColumnSpan(_peerCapLbl, 2);

        var txBtnRow = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true };
        txBtnRow.Controls.Add(_txScanBtn);
        txBtnRow.Controls.Add(_txStartBtn);
        txTbl.Controls.Add(txBtnRow, 0, 9);
        txTbl.SetColumnSpan(txBtnRow, 2);

        txGroup.Controls.Add(txTbl);
        root.Controls.Add(txGroup, 0, 1);

        // Right Card: Android -> PC (Speaker RX + Dedicated Mic RX :7348)
        var rxGroup = MakeCard("PC Receiver & Mic Uplink (:7345 Audio / :7348 Mic)");
        var rxTbl = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 11, Padding = new Padding(8) };
        rxTbl.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 120));
        rxTbl.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        StyleInput(_rxOutCombo);
        StyleInput(_micOutCombo);
        StyleButton(_rxObsPresetBtn);
        StylePrimaryButton(_rxStartBtn);
        StylePrimaryButton(_micStartBtn);

        AddRow(rxTbl, 0, "Output Device", _rxOutCombo);
        rxTbl.Controls.Add(_rxExclusiveChk, 0, 1);
        rxTbl.SetColumnSpan(_rxExclusiveChk, 2);

        var volRow = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true };
        _rxVolBar.Width = 200;
        volRow.Controls.Add(_rxVolBar);
        volRow.Controls.Add(_rxVolLbl);
        AddRow(rxTbl, 2, "SW Volume", volRow);

        var rxBtnRow = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true };
        rxBtnRow.Controls.Add(_rxObsPresetBtn);
        rxBtnRow.Controls.Add(_rxStartBtn);
        rxTbl.Controls.Add(rxBtnRow, 0, 3);
        rxTbl.SetColumnSpan(rxBtnRow, 2);

        _rxNowPlayingLbl.ForeColor = Color.FromArgb(145, 214, 255);
        rxTbl.Controls.Add(_rxNowPlayingLbl, 0, 4);
        rxTbl.SetColumnSpan(_rxNowPlayingLbl, 2);

        var mediaRow = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true };
        var bPrev = StyleButton(new Button { Text = "Prev", Width = 62 });
        var bPlay = StyleButton(new Button { Text = "Play/Pause", Width = 88 });
        var bNext = StyleButton(new Button { Text = "Next", Width = 62 });
        var bVm = StyleButton(new Button { Text = "Vol -", Width = 58 });
        var bVp = StyleButton(new Button { Text = "Vol +", Width = 58 });
        bPrev.Click += (_, _) => _engine.SendRemoteCommand(Protocol.CmdPrev);
        bPlay.Click += (_, _) => _engine.SendRemoteCommand(Protocol.CmdPause);
        bNext.Click += (_, _) => _engine.SendRemoteCommand(Protocol.CmdNext);
        bVm.Click += (_, _) => _engine.SendRemoteCommand(Protocol.CmdVolDown);
        bVp.Click += (_, _) => _engine.SendRemoteCommand(Protocol.CmdVolUp);
        mediaRow.Controls.AddRange(new Control[] { bPrev, bPlay, bNext, bVm, bVp });
        AddRow(rxTbl, 5, "Remote Media", mediaRow);

        var micSep = new Label { Text = "── Android Microphone Receiver (:7348) ──", ForeColor = Color.FromArgb(74, 217, 184), AutoSize = true, Margin = new Padding(0, 6, 0, 2) };
        rxTbl.Controls.Add(micSep, 0, 6);
        rxTbl.SetColumnSpan(micSep, 2);

        AddRow(rxTbl, 7, "Mic Output", _micOutCombo);

        var micVolRow = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true };
        _micGainBar.Width = 175;
        micVolRow.Controls.Add(_micGainBar);
        micVolRow.Controls.Add(_micGainLbl);
        micVolRow.Controls.Add(_micMuteChk);
        AddRow(rxTbl, 8, "Mic Gain", micVolRow);

        rxTbl.Controls.Add(_micStartBtn, 0, 9);
        rxTbl.SetColumnSpan(_micStartBtn, 2);

        var tipLbl = new Label
        {
            Text = "Duplex tip: Pick VB-Cable/VoiceMeeter as Mic Output so Discord/OBS hears your phone mic.",
            ForeColor = Color.FromArgb(165, 175, 195),
            AutoSize = true
        };
        rxTbl.Controls.Add(tipLbl, 0, 10);
        rxTbl.SetColumnSpan(tipLbl, 2);

        rxGroup.Controls.Add(rxTbl);
        root.Controls.Add(rxGroup, 1, 1);

        // Log Panel
        _logBox.Dock = DockStyle.Fill;
        _logBox.BackColor = Color.FromArgb(12, 14, 19);
        _logBox.ForeColor = Color.FromArgb(182, 224, 196);
        _logBox.BorderStyle = BorderStyle.FixedSingle;
        root.Controls.Add(_logBox, 0, 2);
        root.SetColumnSpan(_logBox, 2);

        Controls.Add(root);
    }

    private void WireEvents()
    {
        _engine.Log += msg => BeginInvoke(() => AppendLog(msg));
        _engine.NowPlayingChanged += np => BeginInvoke(() => _rxNowPlayingLbl.Text = np);
        _engine.TelemetryChanged += line => BeginInvoke(() => _telemetryLbl.Text = line);
        _engine.SenderStopped += () => BeginInvoke(() => { _txStartBtn.Text = "Start PC Sender"; UpdateDuplexLabel(); });
        _engine.ReceiverStopped += () => BeginInvoke(() => { _rxStartBtn.Text = "Start PC Receiver (LAN + USB Tether + BT SPP)"; UpdateDuplexLabel(); });
        _engine.MicReceiverStopped += () => BeginInvoke(() => { _micStartBtn.Text = "Start Mic RX (:7348)"; UpdateDuplexLabel(); });

        _latencyCombo.SelectedIndexChanged += (_, _) =>
        {
            _engine.ActiveLatencyProfile = _latencyCombo.SelectedIndex switch
            {
                0 => LatencyProfile.UltraLow,
                2 => LatencyProfile.Safe40ms,
                _ => LatencyProfile.AutoAdaptive
            };
            AppendLog($"Latency profile set to {_latencyCombo.SelectedItem}");
        };

        _adbSetupBtn.Click += (_, _) =>
        {
            var (ok, msg) = AdbTunnel.SetupTunnel();
            AppendLog(msg);
            if (ok)
            {
                _txHostBox.Text = "127.0.0.1";
                _txTopologyCombo.SelectedIndex = 0; // TCP over ADB tunnel
            }
        };

        _adbRemoveBtn.Click += (_, _) =>
        {
            var (_, msg) = AdbTunnel.RemoveTunnel();
            AppendLog(msg);
        };

        _duplexBtn.Click += (_, _) =>
        {
            if (_engine.IsSending && _engine.IsMicReceiving)
            {
                _engine.StopSender();
                _engine.StopMicReceiver();
                UpdateDuplexLabel();
                return;
            }
            if (!_engine.IsSending) _txStartBtn.PerformClick();
            if (!_engine.IsMicReceiving) _micStartBtn.PerformClick();
            UpdateDuplexLabel();
        };

        _micGainBar.Scroll += (_, _) =>
        {
            _micGainLbl.Text = $"{_micGainBar.Value}%";
            _engine.MicGain = _micGainBar.Value / 100f;
        };

        _micMuteChk.CheckedChanged += (_, _) => _engine.MicMuted = _micMuteChk.Checked;

        _micStartBtn.Click += (_, _) =>
        {
            if (_engine.IsMicReceiving)
            {
                _engine.StopMicReceiver();
                _micStartBtn.Text = "Start Mic RX (:7348)";
                UpdateDuplexLabel();
                return;
            }
            string? micOutId = _micOutCombo.SelectedIndex >= 0 && _micOutCombo.SelectedIndex < _endpoints.Count
                ? _endpoints[_micOutCombo.SelectedIndex].Id
                : null;
            _engine.StartMicReceiver(micOutId);
            _micStartBtn.Text = "Stop Mic RX (:7348)";
            UpdateDuplexLabel();
        };

        _txScanBtn.Click += (_, _) => ScanPeers();
        _txPeerCombo.SelectedIndexChanged += (_, _) =>
        {
            int idx = _txPeerCombo.SelectedIndex;
            if (idx >= 0 && idx < _peers.Count)
            {
                var p = _peers[idx];
                _txHostBox.Text = p.Host;
                if (p.Capabilities != null)
                {
                    _peerCapLbl.Text = $"Receiver Caps ({p.Capabilities.Os}): max {p.Capabilities.MaxRateHz / 1000f:0.#} kHz ({p.Capabilities.ActiveOutLabel})";
                }
            }
        };

        _txStartBtn.Click += (_, _) =>
        {
            if (_engine.IsSending)
            {
                _engine.StopSender();
                _txStartBtn.Text = "Start PC Sender";
                return;
            }
            string transport = _txTopologyCombo.SelectedIndex switch
            {
                1 => "net-udp",
                2 => "usb-aoa",
                3 => "usb-aoa",
                4 => "bt-spp",
                _ => "net-tcp"
            };
            string? capId = _txCaptureCombo.SelectedIndex >= 0 && _txCaptureCombo.SelectedIndex < _endpoints.Count
                ? _endpoints[_txCaptureCombo.SelectedIndex].Id
                : null;
            int sr = _txRateCombo.SelectedItem is int r ? r : 96000;
            int bits = _txBitsCombo.SelectedIndex switch { 0 => 16, 2 => 32, _ => 24 };
            ulong btAddr = _txBtCombo.SelectedIndex >= 0 && _txBtCombo.SelectedIndex < _btDevices.Count
                ? _btDevices[_txBtCombo.SelectedIndex].Address
                : 0UL;

            _engine.StartSender(capId, transport, _txHostBox.Text.Trim(), btAddr, sr, bits, _txMatchRateChk.Checked);
            _txStartBtn.Text = "Stop PC Sender";
        };

        _rxObsPresetBtn.Click += (_, _) =>
        {
            _rxExclusiveChk.Checked = false;
            _rxVolBar.Value = 100;
            _engine.SoftwareGain = 1.0f;
            int cableIdx = _endpoints.FindIndex(e =>
                e.FriendlyName.Contains("CABLE", StringComparison.OrdinalIgnoreCase)
                || e.FriendlyName.Contains("OBS", StringComparison.OrdinalIgnoreCase)
                || e.FriendlyName.Contains("VoiceMeeter", StringComparison.OrdinalIgnoreCase)
                || e.FriendlyName.Contains("Virtual", StringComparison.OrdinalIgnoreCase));
            if (cableIdx >= 0)
            {
                _rxOutCombo.SelectedIndex = cableIdx;
                AppendLog($"OBS Mixer preset selected virtual output: {_endpoints[cableIdx].FriendlyName}");
            }
            else
            {
                AppendLog("OBS Mixer preset enabled (tip: install VB-Cable for isolated OBS input routing).");
            }
            if (!_engine.IsReceiving)
            {
                _rxStartBtn.PerformClick();
            }
        };

        _rxVolBar.Scroll += (_, _) =>
        {
            _rxVolLbl.Text = $"{_rxVolBar.Value}%";
            _engine.SoftwareGain = _rxVolBar.Value / 100f;
        };

        _rxStartBtn.Click += (_, _) =>
        {
            if (_engine.IsReceiving)
            {
                _engine.StopReceiver();
                _rxStartBtn.Text = "Start PC Receiver (LAN + USB Tether + BT SPP)";
                return;
            }
            string? outId = _rxOutCombo.SelectedIndex >= 0 && _rxOutCombo.SelectedIndex < _endpoints.Count
                ? _endpoints[_rxOutCombo.SelectedIndex].Id
                : null;
            _engine.StartReceiver(outId, _rxExclusiveChk.Checked);
            _rxStartBtn.Text = "Stop PC Receiver";
        };

        FormClosing += (_, _) => _engine.Dispose();
    }

    private void RefreshDevicesAndIps()
    {
        _endpoints.Clear();
        _endpoints.AddRange(WasapiEngine.ListRenderEndpoints());
        _txCaptureCombo.Items.Clear();
        _rxOutCombo.Items.Clear();
        _micOutCombo.Items.Clear();
        foreach (var ep in _endpoints)
        {
            _txCaptureCombo.Items.Add(ep.FriendlyName);
            _rxOutCombo.Items.Add(ep.FriendlyName);
            _micOutCombo.Items.Add(ep.FriendlyName);
        }
        var def = WasapiEngine.GetDefaultRenderEndpoint();
        int defIdx = def != null ? _endpoints.FindIndex(e => e.Id == def.Id) : 0;
        int cableIdx = _endpoints.FindIndex(e =>
            e.FriendlyName.Contains("CABLE", StringComparison.OrdinalIgnoreCase)
            || e.FriendlyName.Contains("VoiceMeeter", StringComparison.OrdinalIgnoreCase)
            || e.FriendlyName.Contains("Virtual", StringComparison.OrdinalIgnoreCase));
        if (_txCaptureCombo.Items.Count > 0) _txCaptureCombo.SelectedIndex = Math.Max(0, defIdx);
        if (_rxOutCombo.Items.Count > 0) _rxOutCombo.SelectedIndex = Math.Max(0, defIdx);
        if (_micOutCombo.Items.Count > 0) _micOutCombo.SelectedIndex = cableIdx >= 0 ? cableIdx : Math.Max(0, defIdx);

        _btDevices.Clear();
        _btDevices.AddRange(BluetoothSpp.ListPairedDevices());
        _txBtCombo.Items.Clear();
        foreach (var b in _btDevices) _txBtCombo.Items.Add($"{b.Name} ({b.FormattedAddress})");
        if (_txBtCombo.Items.Count > 0) _txBtCombo.SelectedIndex = 0;

        var ips = MdnsAndDiscovery.GetLocalIpv4Addresses();
        _ipBannerLbl.Text = ips.Count > 0
            ? $"PC IPs (Wi-Fi / USB Tether): {string.Join(" , ", ips)}"
            : "No active IPv4 interface detected";
        AppendLog($"Refreshed {_endpoints.Count} audio outputs, {_btDevices.Count} Bluetooth peers.");
    }

    private void UpdateDuplexLabel()
    {
        _duplexBtn.Text = (_engine.IsSending && _engine.IsMicReceiving)
            ? "Stop Two-Way Duplex"
            : "Start Two-Way Duplex";
    }

    private void ScanPeers()
    {
        _peers.Clear();
        _txPeerCombo.Items.Clear();
        AppendLog("Scanning LAN UDP:7346 + mDNS _dacit._tcp.local...");
        _engine.Discovery.ScanOnce(peer => BeginInvoke(() =>
        {
            if (_peers.Any(p => p.Host == peer.Host)) return;
            _peers.Add(peer);
            string tag = peer.ViaMdns ? "[mDNS]" : "[UDP]";
            string rateTxt = peer.Capabilities != null ? $" {peer.Capabilities.MaxRateHz / 1000f:0.#}k" : "";
            _txPeerCombo.Items.Add($"{peer.Name} ({peer.Host}) {tag}{rateTxt}");
            if (_txPeerCombo.Items.Count == 1) _txPeerCombo.SelectedIndex = 0;
        }));
    }

    private void AppendLog(string msg)
    {
        if (_logBox.Items.Count > 300) _logBox.Items.RemoveAt(0);
        _logBox.Items.Add($"[{DateTime.Now:HH:mm:ss}] {msg}");
        _logBox.TopIndex = _logBox.Items.Count - 1;
    }

    private static GroupBox MakeCard(string title) => new()
    {
        Text = title,
        Dock = DockStyle.Fill,
        ForeColor = Color.FromArgb(145, 200, 255),
        BackColor = Color.FromArgb(24, 28, 38),
        Padding = new Padding(6),
        Margin = new Padding(6)
    };

    private static void AddRow(TableLayoutPanel t, int row, string label, Control ctl)
    {
        var lbl = new Label { Text = label, ForeColor = Color.FromArgb(200, 208, 224), AutoSize = true, Anchor = AnchorStyles.Left };
        ctl.Dock = DockStyle.Fill;
        t.Controls.Add(lbl, 0, row);
        t.Controls.Add(ctl, 1, row);
    }

    private static void StyleInput(Control c)
    {
        c.BackColor = Color.FromArgb(34, 40, 54);
        c.ForeColor = Color.FromArgb(240, 244, 252);
    }

    private static Button StyleButton(Button b)
    {
        b.FlatStyle = FlatStyle.Flat;
        b.BackColor = Color.FromArgb(44, 52, 70);
        b.ForeColor = Color.White;
        b.AutoSize = true;
        b.Padding = new Padding(8, 4, 8, 4);
        return b;
    }

    private static Button StylePrimaryButton(Button b)
    {
        b.FlatStyle = FlatStyle.Flat;
        b.BackColor = Color.FromArgb(37, 118, 210);
        b.ForeColor = Color.White;
        b.AutoSize = true;
        b.Padding = new Padding(12, 5, 12, 5);
        return b;
    }
}

public sealed class DacItDesktopEngine : IDisposable
{
    public MdnsAndDiscovery Discovery { get; } = new();
    public event Action<string>? Log;
    public event Action<string>? NowPlayingChanged;
    public event Action<string>? TelemetryChanged;
    public event Action? SenderStopped;
    public event Action? ReceiverStopped;
    public event Action? MicReceiverStopped;

    public volatile bool IsSending;
    public volatile bool IsReceiving;
    public volatile bool IsMicReceiving;
    public volatile float SoftwareGain = 1.0f;
    public volatile float MicGain = 1.0f;
    public volatile bool MicMuted;
    public volatile LatencyProfile ActiveLatencyProfile = LatencyProfile.AutoAdaptive;
    private volatile float _lastRttMs;
    private volatile bool _rxMediaPaused;

    private CancellationTokenSource? _txCts;
    private CancellationTokenSource? _rxCts;
    private CancellationTokenSource? _micCts;
    private TcpListener? _rxTcp;
    private TcpListener? _rxCmdTcp;
    private UdpClient? _rxUdp;
    private TcpListener? _micTcp;
    private UdpClient? _micUdp;
    private IntPtr _rxBtSock = IntPtr.Zero;
    private readonly ConcurrentDictionary<int, Stream> _activeRxCmdReplies = new();
    private int _nextCmdClientId;

    private int RenderBufferMs() => ActiveLatencyProfile switch
    {
        LatencyProfile.UltraLow => 15,
        LatencyProfile.Safe40ms => 45,
        _ => 25
    };

    private int LoopbackBufferMs() => ActiveLatencyProfile switch
    {
        LatencyProfile.UltraLow => 10,
        LatencyProfile.Safe40ms => 30,
        _ => 20
    };

    public void StartSender(string? loopbackDeviceId, string transport, string targetHost, ulong btAddr, int sampleRate, int bits, bool matchReceiverMaxRate)
    {
        StopSender();
        _txCts = new CancellationTokenSource();
        var ct = _txCts.Token;
        IsSending = true;

        new Thread(() => RunSenderLoop(loopbackDeviceId, transport, targetHost, btAddr, sampleRate, bits, matchReceiverMaxRate, ct))
        { IsBackground = true, Name = "dacit-win-tx" }.Start();
    }

    public void StopSender()
    {
        IsSending = false;
        try { _txCts?.Cancel(); } catch { }
        SenderStopped?.Invoke();
    }

    public void StartReceiver(string? renderDeviceId, bool exclusive)
    {
        StopReceiver();
        _rxCts = new CancellationTokenSource();
        var ct = _rxCts.Token;
        IsReceiving = true;

        var supportedRates = WasapiEngine.ProbeEndpointSupportedRates(renderDeviceId);
        int maxSr = supportedRates.Count > 0 ? supportedRates.Max() : 192000;
        string devName = WasapiEngine.ListRenderEndpoints().FirstOrDefault(e => e.Id == renderDeviceId)?.FriendlyName ?? "Windows Output";
        Discovery.StartResponder(
            $"{Environment.MachineName} [Win]",
            () => Protocol.BuildCapabilitiesJson("Windows", maxSr, supportedRates, exclusive, devName)
        );

        new Thread(() => AcceptTcpAudioLoop(renderDeviceId, exclusive, ct)) { IsBackground = true, Name = "dacit-win-rx-tcp" }.Start();
        new Thread(() => AcceptTcpCmdLoop(maxSr, supportedRates, exclusive, devName, ct)) { IsBackground = true, Name = "dacit-win-rx-cmd" }.Start();
        new Thread(() => AcceptUdpPortLoop(Protocol.Port, renderDeviceId, exclusive, isMicPort: false, ct)) { IsBackground = true, Name = "dacit-win-rx-udp" }.Start();
        new Thread(() => AcceptBtSppLoop(renderDeviceId, exclusive, ct)) { IsBackground = true, Name = "dacit-win-rx-bt" }.Start();

        Log?.Invoke($"PC Receiver started (max {maxSr} Hz, {(exclusive ? "WASAPI Exclusive" : "WASAPI Shared")}, buf={RenderBufferMs()}ms, Output: {devName})");
    }

    public void StopReceiver()
    {
        IsReceiving = false;
        try { _rxCts?.Cancel(); } catch { }
        try { _rxTcp?.Stop(); } catch { }
        try { _rxCmdTcp?.Stop(); } catch { }
        try { _rxUdp?.Close(); } catch { }
        if (_rxBtSock != IntPtr.Zero) { BluetoothSpp.CloseSocket(_rxBtSock); _rxBtSock = IntPtr.Zero; }
        ReceiverStopped?.Invoke();
    }

    public void StartMicReceiver(string? micRenderDeviceId)
    {
        StopMicReceiver();
        _micCts = new CancellationTokenSource();
        var ct = _micCts.Token;
        IsMicReceiving = true;

        string devName = WasapiEngine.ListRenderEndpoints().FirstOrDefault(e => e.Id == micRenderDeviceId)?.FriendlyName ?? "Default Output";
        new Thread(() => AcceptMicTcpLoop(micRenderDeviceId, ct)) { IsBackground = true, Name = "dacit-win-mic-tcp" }.Start();
        new Thread(() => AcceptUdpPortLoop(Protocol.MicPort, micRenderDeviceId, exclusive: false, isMicPort: true, ct)) { IsBackground = true, Name = "dacit-win-mic-udp" }.Start();
        Log?.Invoke($"Mic Receiver listening on TCP/UDP :{Protocol.MicPort} -> {devName}");
    }

    public void StopMicReceiver()
    {
        IsMicReceiving = false;
        try { _micCts?.Cancel(); } catch { }
        try { _micTcp?.Stop(); } catch { }
        try { _micUdp?.Close(); } catch { }
        MicReceiverStopped?.Invoke();
    }

    public void SendRemoteCommand(byte cmd)
    {
        foreach (var kv in _activeRxCmdReplies)
        {
            var s = kv.Value;
            try { lock (s) { s.WriteByte(cmd); s.Flush(); } }
            catch { _activeRxCmdReplies.TryRemove(kv.Key, out _); }
        }
    }

    private void RunSenderLoop(string? capId, string transport, string host, ulong btAddr, int reqRate, int bits, bool matchDac, CancellationToken ct)
    {
        UsbAoaHost? aoa = null;
        TcpClient? tcpAudio = null;
        TcpClient? tcpCmd = null;
        UdpClient? udp = null;
        BluetoothSpp.RfcommStream? bt = null;
        WasapiLoopbackCapture? capture = null;

        try
        {
            int effectiveRate = reqRate;
            _senderPaused = false;

            if (transport is "net-tcp" or "net-udp")
            {
                try
                {
                    tcpCmd = new TcpClient();
                    tcpCmd.Connect(host, Protocol.CmdPort);
                    var cs = tcpCmd.GetStream();
                    cs.WriteByte(Protocol.CmdStatePlaying);
                    var winCap = Encoding.UTF8.GetBytes(Protocol.BuildCapabilitiesJson("Windows", 384000, new[] { 44100, 48000, 88200, 96000, 176400, 192000, 384000 }, false, "Windows Loopback"));
                    var capFrame = Protocol.BuildExtFrame(Protocol.ExtCapabilities, winCap);
                    cs.Write(capFrame, 0, capFrame.Length);

                    int capMax = WaitPeerMaxRate(cs, ct);
                    if (matchDac && capMax > 0 && effectiveRate > capMax)
                    {
                        effectiveRate = capMax;
                        Log?.Invoke($"Matched Receiver DAC max sample rate: {effectiveRate} Hz");
                    }
                    StartCmdReaderThread(cs, cs, ct);
                }
                catch (Exception ex)
                {
                    Log?.Invoke($"Control channel {host}:7347 skipped ({ex.Message})");
                }
            }

            int enc = bits switch { 16 => Protocol.EncPcm16, 32 => Protocol.EncPcmFloat, _ => Protocol.EncPcm24 };
            int loopBufMs = LoopbackBufferMs();
            capture = WasapiEngine.OpenLoopbackCapture(capId, effectiveRate, loopBufMs);
            Log?.Invoke($"WASAPI loopback active: capRate={capture.SampleRate} Hz -> stream={effectiveRate} Hz ({bits}-bit, buf={loopBufMs}ms)");

            Stream? framedTarget = null;
            int streamId = Random.Shared.Next();
            int udpSeq = 0;

            if (transport == "net-tcp")
            {
                tcpAudio = new TcpClient { NoDelay = true };
                tcpAudio.Connect(host, Protocol.Port);
                var s = tcpAudio.GetStream();
                byte[] hdr = Protocol.BuildStreamHeader(Protocol.Magic, effectiveRate, 2, enc);
                s.Write(hdr, 0, hdr.Length);
                framedTarget = s;
            }
            else if (transport == "net-udp")
            {
                udp = new UdpClient();
                udp.Connect(host, Protocol.Port);
                Log?.Invoke($"Streaming UDP low-latency to {host}:{Protocol.Port}");
            }
            else if (transport == "usb-aoa")
            {
                aoa = new UsbAoaHost();
                if (!aoa.TryAttachAndroidAoa())
                {
                    Log?.Invoke(aoa.Status);
                    return;
                }
                Log?.Invoke(aoa.Status);
                byte[] hdr = Protocol.BuildStreamHeader(Protocol.MagicFramed, effectiveRate, 2, enc);
                aoa.WriteBulk(hdr, hdr.Length);
                StartAoaReturnReader(aoa, ct);
            }
            else if (transport == "bt-spp")
            {
                bt = BluetoothSpp.ConnectSpp(btAddr);
                if (bt == null)
                {
                    Log?.Invoke("Failed to connect Bluetooth RFCOMM SPP socket.");
                    return;
                }
                byte[] hdr = Protocol.BuildStreamHeader(Protocol.MagicFramed, effectiveRate, 2, enc);
                bt.Write(hdr, 0, hdr.Length);
                framedTarget = bt;
            }

            float[] rawBuf = new float[8192];
            byte[] outBytes = new byte[8192 * 4];

            while (!ct.IsCancellationRequested && IsSending)
            {
                int floats = capture.ReadStereoFloat(rawBuf, rawBuf.Length);
                if (floats <= 0)
                {
                    Thread.Sleep(3);
                    continue;
                }
                if (_senderPaused) continue;

                float[] pcmFloats = rawBuf;
                int pcmFloatCount = floats;
                if (capture.SampleRate != effectiveRate)
                {
                    pcmFloats = ResampleStereoLinear(rawBuf, floats, capture.SampleRate, effectiveRate, out pcmFloatCount);
                }

                int byteLen = EncodeStereoFloats(pcmFloats, pcmFloatCount, enc, outBytes);
                if (byteLen <= 0) continue;

                if (transport == "net-tcp" && framedTarget != null)
                {
                    framedTarget.Write(outBytes, 0, byteLen);
                }
                else if (transport == "net-udp" && udp != null)
                {
                    int align = Protocol.BytesPerSampleFrame(enc, 2);
                    int chunkMax = (Protocol.UdpMaxPcmPayload / align) * align;
                    int pos = 0;
                    while (pos < byteLen)
                    {
                        int take = Math.Min(chunkMax, byteLen - pos);
                        byte[] pkt = new byte[Protocol.UdpHeaderSize + take];
                        Protocol.WriteUdpHeader(pkt, streamId, udpSeq++, effectiveRate, 2, enc);
                        Buffer.BlockCopy(outBytes, pos, pkt, Protocol.UdpHeaderSize, take);
                        udp.Send(pkt, pkt.Length);
                        pos += take;
                    }
                }
                else if (transport == "usb-aoa" && aoa != null)
                {
                    byte[] pkt = Protocol.BuildFramedPacket(Protocol.PktAudio, outBytes.AsSpan(0, byteLen));
                    if (!aoa.WriteBulk(pkt, pkt.Length))
                    {
                        Log?.Invoke("USB AOA bulk write failed.");
                        break;
                    }
                }
                else if (transport == "bt-spp" && framedTarget != null)
                {
                    byte[] pkt = Protocol.BuildFramedPacket(Protocol.PktAudio, outBytes.AsSpan(0, byteLen));
                    framedTarget.Write(pkt, 0, pkt.Length);
                }
            }
        }
        catch (Exception ex)
        {
            if (!ct.IsCancellationRequested) Log?.Invoke($"Sender stopped: {ex.Message}");
        }
        finally
        {
            capture?.Dispose();
            tcpAudio?.Dispose();
            tcpCmd?.Dispose();
            udp?.Dispose();
            bt?.Dispose();
            aoa?.Dispose();
            IsSending = false;
            SenderStopped?.Invoke();
        }
    }

    private volatile bool _senderPaused;

    private static int WaitPeerMaxRate(NetworkStream cs, CancellationToken ct)
    {
        int found = 0;
        var parser = new ControlStreamParser(_ => { }, (t, p) =>
        {
            if (t == Protocol.ExtCapabilities)
            {
                var c = Protocol.ParseCapabilitiesJson(Encoding.UTF8.GetString(p));
                if (c != null) found = c.MaxRateHz;
            }
        });
        cs.ReadTimeout = 120;
        byte[] tmp = new byte[1024];
        long until = Environment.TickCount64 + 350;
        while (!ct.IsCancellationRequested && Environment.TickCount64 < until && found == 0)
        {
            try
            {
                int n = cs.Read(tmp, 0, tmp.Length);
                if (n > 0) parser.FeedBytes(tmp.AsSpan(0, n));
            }
            catch { break; }
        }
        cs.ReadTimeout = Timeout.Infinite;
        return found;
    }

    private void StartCmdReaderThread(Stream inStream, Stream replyStream, CancellationToken ct)
    {
        new Thread(() =>
        {
            var parser = new ControlStreamParser(
                b =>
                {
                    bool p = _senderPaused;
                    GsmtcMediaBridge.HandleIncomingCommand(b, ref p);
                    _senderPaused = p;
                },
                (t, p) =>
                {
                    if (t == Protocol.ExtPing)
                    {
                        var pong = Protocol.BuildPongFromPing(p);
                        if (pong.Length > 0) try { lock (replyStream) replyStream.Write(pong, 0, pong.Length); } catch { }
                    }
                });
            byte[] buf = new byte[512];
            while (!ct.IsCancellationRequested && IsSending)
            {
                try
                {
                    int n = inStream.Read(buf, 0, buf.Length);
                    if (n <= 0) break;
                    parser.FeedBytes(buf.AsSpan(0, n));
                }
                catch { break; }
            }
        }) { IsBackground = true }.Start();
    }

    private void StartAoaReturnReader(UsbAoaHost aoa, CancellationToken ct)
    {
        new Thread(() =>
        {
            var parser = new ControlStreamParser(
                b =>
                {
                    bool p = _senderPaused;
                    GsmtcMediaBridge.HandleIncomingCommand(b, ref p);
                    _senderPaused = p;
                },
                (t, p) =>
                {
                    if (t == Protocol.ExtPing)
                    {
                        var pong = Protocol.BuildPongFromPing(p);
                        if (pong.Length > 0)
                        {
                            var pkt = Protocol.BuildFramedPacket(Protocol.PktCmd, pong);
                            aoa.WriteBulk(pkt, pkt.Length);
                        }
                    }
                });
            byte[] buf = new byte[512];
            while (!ct.IsCancellationRequested && IsSending && aoa.IsConnected)
            {
                int n = aoa.ReadBulk(buf);
                if (n > 0) parser.FeedBytes(buf.AsSpan(0, n));
                else Thread.Sleep(25);
            }
        }) { IsBackground = true }.Start();
    }

    private void AcceptTcpAudioLoop(string? devId, bool exclusive, CancellationToken ct)
    {
        try
        {
            _rxTcp = new TcpListener(IPAddress.Any, Protocol.Port);
            _rxTcp.Start();
            while (!ct.IsCancellationRequested && IsReceiving)
            {
                var client = _rxTcp.AcceptTcpClient();
                client.NoDelay = true;
                new Thread(() => HandleStreamSession(client.GetStream(), devId, exclusive, ct)) { IsBackground = true }.Start();
            }
        }
        catch { }
    }

    private void AcceptTcpCmdLoop(int maxSr, IReadOnlyList<int> rates, bool exclusive, string devName, CancellationToken ct)
    {
        try
        {
            _rxCmdTcp = new TcpListener(IPAddress.Any, Protocol.CmdPort);
            _rxCmdTcp.Start();
            while (!ct.IsCancellationRequested && IsReceiving)
            {
                var client = _rxCmdTcp.AcceptTcpClient();
                int clientId = Interlocked.Increment(ref _nextCmdClientId);
                new Thread(() =>
                {
                    try
                    {
                        var ns = client.GetStream();
                        _activeRxCmdReplies[clientId] = ns;
                        byte[] capPayload = Encoding.UTF8.GetBytes(Protocol.BuildCapabilitiesJson("Windows", maxSr, rates, exclusive, devName));
                        byte[] capFrame = Protocol.BuildExtFrame(Protocol.ExtCapabilities, capPayload);
                        lock (ns) { ns.Write(capFrame, 0, capFrame.Length); ns.Flush(); }

                        // Periodic ping for live RTT measurement
                        new Thread(() =>
                        {
                            while (!ct.IsCancellationRequested && IsReceiving && client.Connected)
                            {
                                Thread.Sleep(2000);
                                if (!client.Connected) break;
                                try
                                {
                                    var ping = Protocol.BuildPingFrame(System.Diagnostics.Stopwatch.GetTimestamp());
                                    lock (ns) { ns.Write(ping, 0, ping.Length); ns.Flush(); }
                                }
                                catch { break; }
                            }
                        }) { IsBackground = true }.Start();

                        var parser = new ControlStreamParser(
                            b =>
                            {
                                bool p = _rxMediaPaused;
                                GsmtcMediaBridge.HandleIncomingCommand(b, ref p);
                                _rxMediaPaused = p;
                            },
                            (t, p) =>
                            {
                                if (t == Protocol.ExtPing)
                                {
                                    var pong = Protocol.BuildPongFromPing(p);
                                    if (pong.Length > 0) lock (ns) { ns.Write(pong, 0, pong.Length); ns.Flush(); }
                                }
                                else if (t == Protocol.ExtPong)
                                {
                                    var sentTs = Protocol.ParsePongSenderNs(p);
                                    if (sentTs.HasValue)
                                    {
                                        double rttMs = (System.Diagnostics.Stopwatch.GetTimestamp() - sentTs.Value) * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
                                        if (rttMs is >= 0 and <= 5000) _lastRttMs = (float)rttMs;
                                    }
                                }
                                else if (t == Protocol.ExtMeta)
                                {
                                    NowPlayingChanged?.Invoke(Encoding.UTF8.GetString(p));
                                }
                                else if (t == Protocol.ExtCodecConfig)
                                {
                                    var cfg = Protocol.ParseCodecConfigPayload(p);
                                    if (cfg.HasValue)
                                    {
                                        Log?.Invoke($"Received CSD-0 codec config via control channel: {CompressedCodecState.CodecName(cfg.Value.Enc)} {cfg.Value.SampleRate}Hz ({cfg.Value.Csd0.Length} B)");
                                    }
                                }
                            });
                        byte[] buf = new byte[2048];
                        while (!ct.IsCancellationRequested && IsReceiving)
                        {
                            int n = ns.Read(buf, 0, buf.Length);
                            if (n <= 0) break;
                            parser.FeedBytes(buf.AsSpan(0, n));
                        }
                    }
                    catch { }
                    finally
                    {
                        _activeRxCmdReplies.TryRemove(clientId, out _);
                        client.Dispose();
                    }
                }) { IsBackground = true }.Start();
            }
        }
        catch { }
    }

    private void AcceptMicTcpLoop(string? devId, CancellationToken ct)
    {
        try
        {
            _micTcp = new TcpListener(IPAddress.Any, Protocol.MicPort);
            _micTcp.Start();
            while (!ct.IsCancellationRequested && IsMicReceiving)
            {
                var client = _micTcp.AcceptTcpClient();
                client.NoDelay = true;
                new Thread(() => HandleStreamSession(client.GetStream(), devId, exclusive: false, ct, isMicStream: true)) { IsBackground = true }.Start();
            }
        }
        catch { }
    }

    private sealed class UdpJitterSession : IDisposable
    {
        public readonly string Key;
        public readonly UdpFragmentReassembler Reassembler = new(timeoutMs: 140);
        public readonly AdaptiveJitterBuffer JitterBuffer;
        public readonly WasapiRenderer Renderer;
        public readonly CompressedCodecState CodecState;
        public readonly int SampleRate;
        public readonly int Channels;
        public readonly int Encoding;
        public readonly bool IsMic;
        public readonly object Sync = new();
        public long LastPacketMs;
        public volatile bool Closed;

        public UdpJitterSession(string key, int sr, int ch, int enc, bool isMic, WasapiRenderer renderer)
        {
            Key = key;
            SampleRate = sr;
            Channels = ch;
            Encoding = enc;
            IsMic = isMic;
            Renderer = renderer;
            JitterBuffer = new AdaptiveJitterBuffer(enc, sr, ch);
            CodecState = new CompressedCodecState(enc, sr, ch);
            LastPacketMs = Environment.TickCount64;
        }

        public void Dispose()
        {
            Closed = true;
            try { Renderer.Dispose(); } catch { }
        }
    }

    private void AcceptUdpPortLoop(int port, string? devId, bool exclusive, bool isMicPort, CancellationToken ct)
    {
        UdpClient? udp = null;
        try
        {
            udp = new UdpClient(port);
            if (isMicPort) _micUdp = udp;
            else _rxUdp = udp;

            var sessions = new ConcurrentDictionary<string, UdpJitterSession>();
            long lastStatsEmit = 0;

            bool LoopAlive() => !ct.IsCancellationRequested && (isMicPort ? IsMicReceiving : IsReceiving);

            // Background playout pump draining jitter buffers at smooth cadence
            new Thread(() =>
            {
                var decodeBuf = new float[8192];
                while (LoopAlive())
                {
                    long now = Environment.TickCount64;
                    bool emittedAny = false;
                    foreach (var kv in sessions)
                    {
                        var sess = kv.Value;
                        if (now - Interlocked.Read(ref sess.LastPacketMs) > 3000)
                        {
                            if (sessions.TryRemove(kv.Key, out var dead)) dead.Dispose();
                            continue;
                        }
                        EmittedUdpFrame? emitted;
                        JitterBufferStats? stats = null;
                        lock (sess.Sync)
                        {
                            sess.Reassembler.EvictExpired(now);
                            emitted = sess.JitterBuffer.PollNext(now, ActiveLatencyProfile);
                            if (now - lastStatsEmit >= 350)
                            {
                                lastStatsEmit = now;
                                stats = sess.JitterBuffer.GetStats(ActiveLatencyProfile, sess.Reassembler.DroppedFrames);
                            }
                        }
                        if (emitted.HasValue)
                        {
                            emittedAny = true;
                            var data = emitted.Value.Data;
                            if (CompressedCodecState.IsCompressed(sess.Encoding))
                            {
                                if (!sess.CodecState.WarnedUnsupported)
                                {
                                    sess.CodecState.WarnedUnsupported = true;
                                    Log?.Invoke(sess.CodecState.UnsupportedMessage());
                                }
                            }
                            else
                            {
                                int count = DecodeToStereoFloat(data, sess.Encoding, sess.Channels, decodeBuf);
                                if (count > 0)
                                {
                                    float[] toWrite = sess.Renderer.SampleRate != sess.SampleRate
                                        ? ResampleStereoLinear(decodeBuf, count, sess.SampleRate, sess.Renderer.SampleRate, out count)
                                        : decodeBuf;
                                    float gain = sess.IsMic ? (MicMuted ? 0f : MicGain) : SoftwareGain;
                                    sess.Renderer.WriteStereoFloat(toWrite, count, gain);
                                }
                            }
                        }
                        if (stats.HasValue && !isMicPort)
                        {
                            var s = stats.Value;
                            string rttText = _lastRttMs > 0 ? $"{_lastRttMs:0.0} ms" : "—";
                            TelemetryChanged?.Invoke($"RTT {rttText}  |  Jitter {s.JitterMs:0.0} ms  |  Buf {s.TargetBufferMs:0} ms  |  Loss {s.PacketLossPct:0.0}%  |  PLC {s.ConcealedFrames}  |  Reord {s.ReorderedCount}");
                        }
                    }
                    if (!emittedAny) Thread.Sleep(4);
                }
                foreach (var kv in sessions) kv.Value.Dispose();
                sessions.Clear();
            }) { IsBackground = true, Name = $"dacit-udp-pump-{port}" }.Start();

            while (LoopAlive())
            {
                var ep = new IPEndPoint(IPAddress.Any, 0);
                byte[] pkt = udp.Receive(ref ep);
                var parsed = Protocol.ParseUdpDatagram(pkt, pkt.Length);
                if (parsed == null) continue;

                string key = $"{ep.Address}-{parsed.StreamId}";
                if (!sessions.TryGetValue(key, out var sess))
                {
                    foreach (var old in sessions.Keys)
                    {
                        if (old.StartsWith($"{ep.Address}-", StringComparison.Ordinal) && sessions.TryRemove(old, out var oldSess))
                        {
                            oldSess.Dispose();
                        }
                    }
                    var renderer = WasapiEngine.OpenRenderer(devId, parsed.SampleRate, parsed.Channels, exclusive, bufferDurationMs: RenderBufferMs());
                    sess = new UdpJitterSession(key, parsed.SampleRate, parsed.Channels, parsed.Encoding, isMicPort, renderer);
                    if (!sessions.TryAdd(key, sess))
                    {
                        sess.Dispose();
                        sess = sessions[key];
                    }
                    else
                    {
                        Log?.Invoke($"{(isMicPort ? "Mic " : "")}UDP stream active from {ep.Address}: {parsed.SampleRate} Hz {parsed.Channels}ch {CompressedCodecState.CodecName(parsed.Encoding)} (buf={RenderBufferMs()}ms)");
                    }
                }

                long nowMs = Environment.TickCount64;
                Interlocked.Exchange(ref sess.LastPacketMs, nowMs);
                lock (sess.Sync)
                {
                    var frame = sess.Reassembler.Offer(parsed, nowMs);
                    if (frame.HasValue)
                    {
                        if (frame.Value.IsCodecConfig)
                        {
                            var rawCfg = frame.Value.Data;
                            if (rawCfg.Length > 4) sess.CodecState.UpdateCsd0(rawCfg.AsSpan(4).ToArray());
                        }
                        else
                        {
                            sess.JitterBuffer.Offer(frame.Value.Seq, frame.Value.Data, nowMs);
                        }
                    }
                }
            }
        }
        catch { }
        finally
        {
            try { udp?.Close(); } catch { }
        }
    }

    private void AcceptBtSppLoop(string? devId, bool exclusive, CancellationToken ct)
    {
        try
        {
            var srv = BluetoothSpp.BindRfcommServer();
            if (srv == null) return;
            _rxBtSock = srv.Value;
            while (!ct.IsCancellationRequested && IsReceiving)
            {
                var client = BluetoothSpp.AcceptRfcommClient(_rxBtSock);
                if (client != null)
                {
                    new Thread(() => HandleStreamSession(client, devId, exclusive, ct)) { IsBackground = true }.Start();
                }
            }
        }
        catch { }
    }

    private void HandleStreamSession(Stream s, string? devId, bool exclusive, CancellationToken ct, bool isMicStream = false)
    {
        WasapiRenderer? renderer = null;
        try
        {
            byte[] hdr16 = new byte[16];
            if (!Protocol.ReadFully(s, hdr16, 0, 16)) return;
            var (magic, sr, ch, enc) = Protocol.ParseStreamHeader(hdr16);
            if (magic != Protocol.Magic && magic != Protocol.MagicFramed) return;

            var codecState = new CompressedCodecState(enc, sr, ch);
            renderer = WasapiEngine.OpenRenderer(devId, sr, ch, exclusive, bufferDurationMs: RenderBufferMs());
            Log?.Invoke($"{(isMicStream ? "Mic " : "")}TCP stream active: {sr} Hz {ch}ch {CompressedCodecState.CodecName(enc)} -> WASAPI {renderer.SampleRate} Hz ({renderer.BitsPerSample}-bit, buf={RenderBufferMs()}ms)");
            if (CompressedCodecState.IsCompressed(enc))
            {
                Log?.Invoke(codecState.UnsupportedMessage());
            }

            float[] fbuf = new float[16384];
            if (magic == Protocol.MagicFramed)
            {
                byte[] phdr = new byte[5];
                byte[] payload = new byte[65536];
                while (!ct.IsCancellationRequested && (isMicStream ? IsMicReceiving : IsReceiving))
                {
                    if (!Protocol.ReadFully(s, phdr, 0, 5)) break;
                    byte ptype = phdr[0];
                    int plen = BinaryPrimitives.ReadInt32BigEndian(phdr.AsSpan(1, 4));
                    if (plen < 0 || plen > 524_288) break;
                    if (payload.Length < plen) payload = new byte[plen];
                    if (!Protocol.ReadFully(s, payload, 0, plen)) break;
                    if (ptype == Protocol.PktAudio && !CompressedCodecState.IsCompressed(enc))
                    {
                        int fc = DecodeToStereoFloat(payload.AsSpan(0, plen), enc, ch, fbuf);
                        if (fc > 0)
                        {
                            float[] toWrite = renderer.SampleRate != sr
                                ? ResampleStereoLinear(fbuf, fc, sr, renderer.SampleRate, out fc)
                                : fbuf;
                            float gain = isMicStream ? (MicMuted ? 0f : MicGain) : SoftwareGain;
                            renderer.WriteStereoFloat(toWrite, fc, gain);
                        }
                    }
                }
            }
            else
            {
                int frameBytes = Protocol.BytesPerSampleFrame(enc, ch);
                int readChunk = Math.Max(frameBytes * 256, 4096);
                readChunk -= readChunk % frameBytes;
                byte[] raw = new byte[readChunk];
                while (!ct.IsCancellationRequested && (isMicStream ? IsMicReceiving : IsReceiving))
                {
                    int n = s.Read(raw, 0, raw.Length);
                    if (n <= 0) break;
                    if (CompressedCodecState.IsCompressed(enc)) continue;
                    int aligned = n - (n % frameBytes);
                    if (aligned <= 0) continue;
                    int fc = DecodeToStereoFloat(raw.AsSpan(0, aligned), enc, ch, fbuf);
                    if (fc > 0)
                    {
                        float[] toWrite = renderer.SampleRate != sr
                            ? ResampleStereoLinear(fbuf, fc, sr, renderer.SampleRate, out fc)
                            : fbuf;
                        float gain = isMicStream ? (MicMuted ? 0f : MicGain) : SoftwareGain;
                        renderer.WriteStereoFloat(toWrite, fc, gain);
                    }
                }
            }
        }
        catch (Exception ex)
        {
            if (IsReceiving || IsMicReceiving) Log?.Invoke($"{(isMicStream ? "Mic " : "")}RX session closed: {ex.Message}");
        }
        finally
        {
            renderer?.Dispose();
            s.Dispose();
        }
    }

    private static int EncodeStereoFloats(float[] floats, int count, int enc, byte[] dst)
    {
        if (enc == Protocol.EncPcmFloat)
        {
            int bytes = count * 4;
            Buffer.BlockCopy(floats, 0, dst, 0, bytes);
            return bytes;
        }
        if (enc == Protocol.EncPcm24)
        {
            int outPos = 0;
            for (int i = 0; i < count; i++)
            {
                int v = (int)(Math.Clamp(floats[i], -1f, 0.999999f) * 8388607f);
                dst[outPos++] = (byte)v;
                dst[outPos++] = (byte)(v >> 8);
                dst[outPos++] = (byte)(v >> 16);
            }
            return outPos;
        }
        // PCM 16
        int p16 = 0;
        for (int i = 0; i < count; i++)
        {
            short v = (short)(Math.Clamp(floats[i], -1f, 0.999999f) * 32767f);
            dst[p16++] = (byte)v;
            dst[p16++] = (byte)(v >> 8);
        }
        return p16;
    }

    private static int DecodeToStereoFloat(ReadOnlySpan<byte> src, int enc, int ch, float[] dst)
    {
        if (enc == Protocol.EncPcmFloat)
        {
            int samples = Math.Min(src.Length / 4, dst.Length);
            if (ch == 2)
            {
                for (int i = 0; i < samples; i++)
                {
                    dst[i] = BitConverter.ToSingle(src.Slice(i * 4, 4));
                }
                return samples;
            }
            int frames = Math.Min(samples, dst.Length / 2);
            for (int i = 0; i < frames; i++)
            {
                float v = BitConverter.ToSingle(src.Slice(i * 4, 4));
                dst[i * 2] = v;
                dst[i * 2 + 1] = v;
            }
            return frames * 2;
        }
        if (enc == Protocol.EncPcm24)
        {
            int frameBytes = 3 * ch;
            int frames = Math.Min(src.Length / frameBytes, dst.Length / 2);
            for (int i = 0; i < frames; i++)
            {
                int o = i * frameBytes;
                int l = (src[o] & 0xFF) | ((src[o + 1] & 0xFF) << 8) | ((sbyte)src[o + 2] << 16);
                dst[i * 2] = l / 8388608f;
                if (ch == 2)
                {
                    int r = (src[o + 3] & 0xFF) | ((src[o + 4] & 0xFF) << 8) | ((sbyte)src[o + 5] << 16);
                    dst[i * 2 + 1] = r / 8388608f;
                }
                else dst[i * 2 + 1] = dst[i * 2];
            }
            return frames * 2;
        }
        if (enc == Protocol.EncPcm16)
        {
            int frameBytes = 2 * ch;
            int frames = Math.Min(src.Length / frameBytes, dst.Length / 2);
            for (int i = 0; i < frames; i++)
            {
                int o = i * frameBytes;
                short l = BinaryPrimitives.ReadInt16LittleEndian(src.Slice(o, 2));
                dst[i * 2] = l / 32768f;
                if (ch == 2)
                {
                    short r = BinaryPrimitives.ReadInt16LittleEndian(src.Slice(o + 2, 2));
                    dst[i * 2 + 1] = r / 32768f;
                }
                else dst[i * 2 + 1] = dst[i * 2];
            }
            return frames * 2;
        }
        return 0;
    }

    private static float[] ResampleStereoLinear(float[] src, int floatCount, int inRate, int outRate, out int outFloatCount)
    {
        int inFrames = floatCount / 2;
        if (inFrames <= 1 || inRate == outRate)
        {
            outFloatCount = floatCount;
            return src;
        }
        int outFrames = Math.Max(1, (int)Math.Round(inFrames * (double)outRate / inRate));
        var dst = new float[outFrames * 2];
        double step = (double)(inFrames - 1) / Math.Max(1, outFrames - 1);
        for (int i = 0; i < outFrames; i++)
        {
            double pos = i * step;
            int idx = Math.Min((int)pos, inFrames - 1);
            int next = Math.Min(idx + 1, inFrames - 1);
            float frac = (float)(pos - idx);
            dst[i * 2] = src[idx * 2] + (src[next * 2] - src[idx * 2]) * frac;
            dst[i * 2 + 1] = src[idx * 2 + 1] + (src[next * 2 + 1] - src[idx * 2 + 1]) * frac;
        }
        outFloatCount = outFrames * 2;
        return dst;
    }

    public void StopAll()
    {
        StopSender();
        StopReceiver();
        StopMicReceiver();
        Discovery.Dispose();
    }

    public void Dispose() => StopAll();
}
