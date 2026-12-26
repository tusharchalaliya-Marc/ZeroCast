using System.Net;
using System.Net.Sockets;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Networking;
using MarcMirror.Desktop.Protocol;
using MarcMirror.Desktop.Services;
using Xunit;

namespace MarcMirror.Tests;

public sealed class TcpTransportTests
{
    [Fact]
    public async Task TcpTransport_AcceptsLoopbackClient_AndReceivesFramedHandshake()
    {
        var tempLogDir = Path.Combine(Path.GetTempPath(), $"marcmirror-test-logs-{Guid.NewGuid():N}");
        using var logger = new LoggingService(tempLogDir);
        await using var transport = new TcpTransport(logger);

        var port = GetAvailableTcpPort();
        var messageTcs = new TaskCompletionSource<ProtocolMessage>(TaskCreationOptions.RunContinuationsAsynchronously);

        transport.MessageReceived += (_, e) => messageTcs.TrySetResult(e.Message);

        await transport.StartAsync(port, localNetworkOnly: true, CancellationToken.None);
        Assert.True(transport.IsRunning);
        Assert.Equal(ConnectionState.Listening, transport.State);

        using var client = new TcpClient();
        await client.ConnectAsync(IPAddress.Loopback, port);
        await using var stream = client.GetStream();

        var handshake = ProtocolSerializer.CreateJsonMessage(
            MessageType.HandshakeRequest,
            sessionId: 0,
            new HandshakeRequestPayload
            {
                DeviceId = "test-android",
                DeviceName = "Test Phone",
                TransportMode = "usb_tcp"
            });

        await ProtocolSerializer.WriteMessageAsync(stream, handshake, CancellationToken.None);

        var received = await messageTcs.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(MessageType.HandshakeRequest, received.Type);

        var payload = ProtocolSerializer.ReadJsonPayload<HandshakeRequestPayload>(received);
        Assert.NotNull(payload);
        Assert.Equal("Test Phone", payload.DeviceName);

        await transport.StopAsync();
        Assert.False(transport.IsRunning);
        Assert.Equal(ConnectionState.Disconnected, transport.State);
    }

    [Theory]
    [InlineData("127.0.0.1", true)]
    [InlineData("192.168.1.42", true)]
    [InlineData("10.0.0.5", true)]
    [InlineData("172.16.10.20", true)]
    [InlineData("169.254.12.34", true)]
    [InlineData("8.8.8.8", false)]
    [InlineData("1.1.1.1", false)]
    public void IsPrivateOrLoopback_ValidatesAddresses(string ip, bool expected)
    {
        var addr = IPAddress.Parse(ip);
        Assert.Equal(expected, TcpTransport.IsPrivateOrLoopback(addr));
    }

    private static int GetAvailableTcpPort()
    {
        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        listener.Stop();
        return port;
    }
}
