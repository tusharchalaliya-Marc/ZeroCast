using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.Json;
using MarcMirror.Desktop.Models;

namespace MarcMirror.Desktop.Services;

/// <summary>
/// Describes an active IPv4 network adapter classified strictly as USB tethering,
/// Wi-Fi, or wired Ethernet.
/// </summary>
public sealed record AdapterEndpointInfo(
    string Category,
    string AdapterName,
    string Address,
    IPAddress BroadcastAddress,
    bool IsUsb,
    bool IsWiFi);

/// <summary>
/// Real zero-configuration UDP discovery service on port 45801.
/// - Broadcasts PC host presence on EVERY active adapter's directed subnet broadcast
///   so both USB tethering (Remote NDIS, NO USB debugging needed) and Wi-Fi receive beacons.
/// - Listens for Android phone announcements so phones appear automatically in the Dashboard.
/// - Sends targeted connect requests so users can approve on mobile without typing an IP.
/// </summary>
public sealed class DeviceDiscoveryService(LoggingService logger) : IDisposable
{
    public const int DiscoveryUdpPort = 45801;
    private static readonly TimeSpan DeviceExpiry = TimeSpan.FromSeconds(15);

    private readonly LoggingService _logger = logger ?? throw new ArgumentNullException(nameof(logger));
    private readonly Dictionary<string, DeviceInfo> _devices = new(StringComparer.OrdinalIgnoreCase);
    private readonly object _devicesLock = new();
    private readonly JsonSerializerOptions _jsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true
    };

    private UdpClient? _udpClient;
    private CancellationTokenSource? _cts;
    private Task? _listenTask;
    private Task? _beaconTask;
    private int _hostTcpPort = ConnectionInfo.DefaultTcpPort;

    public event EventHandler<IReadOnlyList<DeviceInfo>>? DevicesUpdated;

    public bool IsScanning { get; private set; }
    public bool IsListening => _udpClient is not null;
    public string CurrentWifiName { get; private set; } = GetCurrentWifiSsid();

    public void StartBackgroundDiscovery(int hostTcpPort)
    {
        _hostTcpPort = hostTcpPort;
        CurrentWifiName = GetCurrentWifiSsid();

        if (_udpClient is not null)
        {
            return;
        }

        try
        {
            var client = new UdpClient();
            client.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            client.EnableBroadcast = true;
            client.Client.Bind(new IPEndPoint(IPAddress.Any, DiscoveryUdpPort));

            _udpClient = client;
            _cts = new CancellationTokenSource();
            var ct = _cts.Token;

            _listenTask = Task.Run(() => ListenLoopAsync(client, ct), ct);
            _beaconTask = Task.Run(() => BeaconLoopAsync(client, ct), ct);

            _logger.Info($"Automatic UDP device discovery started on port {DiscoveryUdpPort} (Wi-Fi: {CurrentWifiName}).");
        }
        catch (Exception ex)
        {
            _logger.Warn($"Could not start UDP discovery on port {DiscoveryUdpPort}: {ex.Message}");
        }
    }

    public void StopBackgroundDiscovery()
    {
        try { _cts?.Cancel(); } catch { /* ignore */ }
        try { _udpClient?.Close(); } catch { /* ignore */ }
        try { _udpClient?.Dispose(); } catch { /* ignore */ }

        _udpClient = null;
        _cts?.Dispose();
        _cts = null;
        _listenTask = null;
        _beaconTask = null;
    }

    public async Task<IReadOnlyList<DeviceInfo>> ScanAsync(CancellationToken cancellationToken)
    {
        IsScanning = true;
        CurrentWifiName = GetCurrentWifiSsid();

        try
        {
            if (_udpClient is not null)
            {
                await SendHostBeaconAsync(_udpClient, cancellationToken).ConfigureAwait(false);
            }

            await Task.Delay(350, cancellationToken).ConfigureAwait(false);
            PruneExpiredDevices();
            var snapshot = GetDiscoveredDevices();
            DevicesUpdated?.Invoke(this, snapshot);
            return snapshot;
        }
        finally
        {
            IsScanning = false;
        }
    }

    /// <summary>
    /// Sends a UDP connection request directly to a discovered Android phone.
    /// </summary>
    public async Task SendConnectRequestAsync(DeviceInfo device, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(device);
        if (string.IsNullOrWhiteSpace(device.IpAddress))
        {
            return;
        }

        var client = _udpClient;
        if (client is null)
        {
            return;
        }

        try
        {
            var payload = new DiscoveryPacket
            {
                Type = "connect_request",
                Name = Environment.MachineName,
                TcpPort = _hostTcpPort,
                WifiName = CurrentWifiName
            };

            var bytes = JsonSerializer.SerializeToUtf8Bytes(payload, _jsonOptions);
            var target = new IPEndPoint(IPAddress.Parse(device.IpAddress), DiscoveryUdpPort);
            await client.SendAsync(bytes, target, cancellationToken).ConfigureAwait(false);
            _logger.Info($"Sent connect request to {device.Name} ({device.IpAddress}:{DiscoveryUdpPort}).");
        }
        catch (Exception ex)
        {
            _logger.Warn($"Failed to send connect request to {device.Name}: {ex.Message}");
        }
    }

    public IReadOnlyList<DeviceInfo> GetDiscoveredDevices()
    {
        lock (_devicesLock)
        {
            return [.. _devices.Values.OrderByDescending(d => d.LastSeen)];
        }
    }

    private async Task ListenLoopAsync(UdpClient client, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var result = await client.ReceiveAsync(ct).ConfigureAwait(false);
                var packet = JsonSerializer.Deserialize<DiscoveryPacket>(result.Buffer, _jsonOptions);
                if (packet is null || !string.Equals(packet.Type, "phone_announce", StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                var ip = result.RemoteEndPoint.Address;
                var ipText = ip.ToString();
                var deviceId = string.IsNullOrWhiteSpace(packet.DeviceId) ? ipText : packet.DeviceId;

                // Classify strictly as USB if the phone reported "usb" OR arrived over a USB tethering subnet.
                var isUsb = string.Equals(packet.Transport, "usb", StringComparison.OrdinalIgnoreCase)
                            || IsOnUsbAdapterSubnet(ip);

                var info = new DeviceInfo
                {
                    DeviceId = $"{deviceId}-{(isUsb ? "usb" : "wifi")}",
                    Name = string.IsNullOrWhiteSpace(packet.Name) ? $"Android ({ipText})" : packet.Name,
                    Model = packet.Model ?? string.Empty,
                    IpAddress = ipText,
                    Port = packet.TcpPort > 0 ? packet.TcpPort : _hostTcpPort,
                    TransportMode = isUsb ? ConnectionMode.UsbTcp : ConnectionMode.WiFi,
                    LastSeen = DateTimeOffset.UtcNow
                };

                lock (_devicesLock)
                {
                    _devices[info.DeviceId] = info;
                }

                DevicesUpdated?.Invoke(this, GetDiscoveredDevices());
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
                // Ignore malformed UDP packets on the LAN.
            }
        }
    }

    private async Task BeaconLoopAsync(UdpClient client, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await SendHostBeaconAsync(client, ct).ConfigureAwait(false);
                PruneExpiredDevices();
                await Task.Delay(TimeSpan.FromSeconds(3), ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
                // Keep broadcasting on next interval.
            }
        }
    }

    private async Task SendHostBeaconAsync(UdpClient client, CancellationToken ct)
    {
        var payload = new DiscoveryPacket
        {
            Type = "host_beacon",
            Name = Environment.MachineName,
            TcpPort = _hostTcpPort,
            WifiName = CurrentWifiName
        };

        var bytes = JsonSerializer.SerializeToUtf8Bytes(payload, _jsonOptions);

        // Send to every active adapter's directed subnet broadcast so USB tethering
        // ALWAYS receives beacons even when Wi-Fi is the default route.
        var targets = new HashSet<IPAddress> { IPAddress.Broadcast };
        foreach (var adapter in GetActiveAdapters())
        {
            targets.Add(adapter.BroadcastAddress);
        }

        foreach (var targetIp in targets)
        {
            try
            {
                var endpoint = new IPEndPoint(targetIp, DiscoveryUdpPort);
                await client.SendAsync(bytes, endpoint, ct).ConfigureAwait(false);
            }
            catch
            {
                // Skip unreachable adapter broadcasts.
            }
        }
    }

    private void PruneExpiredDevices()
    {
        var cutoff = DateTimeOffset.UtcNow - DeviceExpiry;
        var changed = false;

        lock (_devicesLock)
        {
            var expiredKeys = _devices
                .Where(kv => kv.Value.LastSeen < cutoff)
                .Select(kv => kv.Key)
                .ToList();

            foreach (var key in expiredKeys)
            {
                _devices.Remove(key);
                changed = true;
            }
        }

        if (changed)
        {
            DevicesUpdated?.Invoke(this, GetDiscoveredDevices());
        }
    }

    private static bool IsOnUsbAdapterSubnet(IPAddress remoteIp)
    {
        if (remoteIp.AddressFamily != AddressFamily.InterNetwork)
        {
            return false;
        }

        var remoteBytes = remoteIp.GetAddressBytes();
        foreach (var adapter in GetActiveAdapters().Where(a => a.IsUsb))
        {
            var localBytes = IPAddress.Parse(adapter.Address).GetAddressBytes();
            if (localBytes[0] == remoteBytes[0] &&
                localBytes[1] == remoteBytes[1] &&
                localBytes[2] == remoteBytes[2])
            {
                return true;
            }
        }

        return false;
    }

    /// <summary>
    /// Enumerates active IPv4 adapters and inspects BOTH Name and Description so Windows
    /// USB tethering adapters ("Remote NDIS based Internet Sharing Device") are detected reliably.
    /// </summary>
    public static IReadOnlyList<AdapterEndpointInfo> GetActiveAdapters()
    {
        var results = new List<AdapterEndpointInfo>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel)
                {
                    continue;
                }

                var combined = $"{ni.Name} {ni.Description}";
                var isUsb = combined.Contains("Remote NDIS", StringComparison.OrdinalIgnoreCase) ||
                            combined.Contains("RNDIS", StringComparison.OrdinalIgnoreCase) ||
                            combined.Contains("USB", StringComparison.OrdinalIgnoreCase) ||
                            combined.Contains("Tether", StringComparison.OrdinalIgnoreCase) ||
                            combined.Contains("Android", StringComparison.OrdinalIgnoreCase);

                var isWiFi = !isUsb &&
                             (ni.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ||
                              combined.Contains("Wi-Fi", StringComparison.OrdinalIgnoreCase) ||
                              combined.Contains("Wireless", StringComparison.OrdinalIgnoreCase));

                var category = isUsb ? "USB" : (isWiFi ? "Wi-Fi" : "Ethernet");

                var props = ni.GetIPProperties();
                foreach (var addr in props.UnicastAddresses)
                {
                    if (addr.Address.AddressFamily != AddressFamily.InterNetwork ||
                        IPAddress.IsLoopback(addr.Address))
                    {
                        continue;
                    }

                    var broadcast = ComputeBroadcastAddress(addr.Address, addr.IPv4Mask);
                    results.Add(new AdapterEndpointInfo(
                        category,
                        ni.Name,
                        addr.Address.ToString(),
                        broadcast,
                        isUsb,
                        isWiFi));
                }
            }
        }
        catch
        {
            // Ignore adapter enumeration failures.
        }

        return results;
    }

    private static IPAddress ComputeBroadcastAddress(IPAddress address, IPAddress? mask)
    {
        if (mask is null || mask.AddressFamily != AddressFamily.InterNetwork)
        {
            return IPAddress.Broadcast;
        }

        var ipBytes = address.GetAddressBytes();
        var maskBytes = mask.GetAddressBytes();
        var broadcastBytes = new byte[4];

        for (var i = 0; i < 4; i++)
        {
            broadcastBytes[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
        }

        return new IPAddress(broadcastBytes);
    }

    /// <summary>
    /// Reads the currently connected Wi-Fi SSID on Windows via netsh (no extra packages required).
    /// </summary>
    public static string GetCurrentWifiSsid()
    {
        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = "netsh",
                Arguments = "wlan show interfaces",
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true
            };

            using var proc = Process.Start(psi);
            if (proc is null)
            {
                return "Not connected";
            }

            var output = proc.StandardOutput.ReadToEnd();
            proc.WaitForExit(1500);

            foreach (var rawLine in output.Split('\n'))
            {
                var line = rawLine.Trim();
                if (line.StartsWith("SSID", StringComparison.OrdinalIgnoreCase) &&
                    !line.StartsWith("BSSID", StringComparison.OrdinalIgnoreCase))
                {
                    var colon = line.IndexOf(':');
                    if (colon > 0 && colon + 1 < line.Length)
                    {
                        var ssid = line[(colon + 1)..].Trim();
                        if (!string.IsNullOrWhiteSpace(ssid))
                        {
                            return ssid;
                        }
                    }
                }
            }
        }
        catch
        {
            // Ignore when Wi-Fi adapter is unavailable.
        }

        return "Not connected";
    }

    public static IReadOnlyList<string> GetLocalHostAddresses()
    {
        var adapters = GetActiveAdapters();
        if (adapters.Count == 0)
        {
            return ["127.0.0.1 (Loopback)"];
        }

        return [.. adapters.Select(a => $"{a.Address} ({a.Category})")];
    }

    public static bool ValidateManualIpAddress(string? ipAddress, out IPAddress? parsed)
    {
        parsed = null;
        if (string.IsNullOrWhiteSpace(ipAddress))
        {
            return false;
        }

        return IPAddress.TryParse(ipAddress.Trim(), out parsed);
    }

    public void Dispose() => StopBackgroundDiscovery();

    private sealed class DiscoveryPacket
    {
        public string Type { get; set; } = string.Empty;
        public string? DeviceId { get; set; }
        public string? Name { get; set; }
        public string? Model { get; set; }
        public string? Transport { get; set; }
        public string? WifiName { get; set; }
        public int TcpPort { get; set; }
    }
}
