using MarcMirror.Desktop.Configuration;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Services;
using Xunit;

namespace MarcMirror.Tests;

public sealed class SettingsServiceTests
{
    [Fact]
    public void SettingsService_SavesAndLoadsJsonRoundTrip()
    {
        var tempDir = Path.Combine(Path.GetTempPath(), $"marcmirror-settings-{Guid.NewGuid():N}");
        Directory.CreateDirectory(tempDir);
        var settingsPath = Path.Combine(tempDir, "settings.json");

        try
        {
            using var logger = new LoggingService(Path.Combine(tempDir, "logs"));
            var service = new SettingsService(logger, settingsPath);

            var custom = new AppSettings
            {
                PreferredResolution = ResolutionPreset.P1440,
                PreferredFps = 90,
                PreferredCodec = VideoCodec.H265,
                PreferredBitrateMbps = 28,
                TcpPort = 46000,
                LastSelectedPage = NavigationPage.Connection
            };

            service.Save(custom);
            Assert.True(File.Exists(settingsPath));

            var reloaded = new SettingsService(logger, settingsPath).Load();
            Assert.Equal(ResolutionPreset.P1440, reloaded.PreferredResolution);
            Assert.Equal(90, reloaded.PreferredFps);
            Assert.Equal(VideoCodec.H265, reloaded.PreferredCodec);
            Assert.Equal(28, reloaded.PreferredBitrateMbps);
            Assert.Equal(46000, reloaded.TcpPort);
            Assert.Equal(NavigationPage.Connection, reloaded.LastSelectedPage);
        }
        finally
        {
            try { Directory.Delete(tempDir, recursive: true); } catch { /* ignore */ }
        }
    }

    [Fact]
    public void SettingsService_RecoversSafelyFromCorruptJson()
    {
        var tempDir = Path.Combine(Path.GetTempPath(), $"marcmirror-corrupt-{Guid.NewGuid():N}");
        Directory.CreateDirectory(tempDir);
        var settingsPath = Path.Combine(tempDir, "settings.json");

        try
        {
            File.WriteAllText(settingsPath, "{ NOT VALID JSON !!!");
            using var logger = new LoggingService(Path.Combine(tempDir, "logs"));
            var service = new SettingsService(logger, settingsPath);

            var recovered = service.Load();
            Assert.Equal(ConnectionInfo.DefaultTcpPort, recovered.TcpPort);
            Assert.Equal(VideoCodec.H264, recovered.PreferredCodec);

            // Original corrupt file should be backed up
            var backups = Directory.GetFiles(tempDir, "settings.json.corrupt-*.bak");
            Assert.Single(backups);
        }
        finally
        {
            try { Directory.Delete(tempDir, recursive: true); } catch { /* ignore */ }
        }
    }
}
