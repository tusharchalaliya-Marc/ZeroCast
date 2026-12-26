using System.Collections.ObjectModel;
using System.Windows;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Services;

namespace MarcMirror.Desktop.ViewModels;

/// <summary>
/// ViewModel for the Performance monitoring and live event log page.
/// Displays only real telemetry — never synthetic FPS or latency numbers.
/// </summary>
public sealed partial class PerformanceViewModel : ObservableObject
{
    private readonly LoggingService _logger;

    [ObservableProperty]
    private string _currentFps = "—";

    [ObservableProperty]
    private string _resolution = "—";

    [ObservableProperty]
    private string _bitrate = "—";

    [ObservableProperty]
    private string _connectionType = "None";

    [ObservableProperty]
    private string _latency = "—";

    [ObservableProperty]
    private string _droppedFrames = "0";

    [ObservableProperty]
    private string _totalFrames = "0";

    [ObservableProperty]
    private string _totalBytes = "0 B";

    [ObservableProperty]
    private string _connectionQuality = "Unknown";

    [ObservableProperty]
    private string _streamStateNote =
        "Live mirroring speed, resolution, and connection health.";

    public ObservableCollection<string> RecentLogs { get; } = [];

    public PerformanceViewModel(ConnectionManager connectionManager, LoggingService logger)
    {
        _logger = logger;

        foreach (var entry in _logger.GetRecentEntries().TakeLast(100))
        {
            RecentLogs.Add(entry.ToString());
        }

        _logger.EntryWritten += (_, entry) => RunOnUi(() =>
        {
            RecentLogs.Insert(0, entry.ToString());
            while (RecentLogs.Count > 150)
            {
                RecentLogs.RemoveAt(RecentLogs.Count - 1);
            }
        });

        connectionManager.StatsUpdated += (_, stats) => RunOnUi(() =>
        {
            CurrentFps = stats.FpsText;
            Resolution = stats.ResolutionText;
            Bitrate = stats.BitrateText;
            ConnectionType = stats.ConnectionTypeText;
            Latency = stats.LatencyText;
            DroppedFrames = stats.DroppedFrames.ToString();
            TotalFrames = stats.TotalFramesReceived.ToString();
            TotalBytes = FormatBytes(stats.TotalBytesReceived);
            ConnectionQuality = stats.Quality.ToString();
            StreamStateNote = stats.HasActiveStream
                ? "Receiving live video from your connected phone."
                : "Live mirroring speed, resolution, and connection health.";
        });
    }

    [RelayCommand]
    private void ClearLogView() => RecentLogs.Clear();

    private static string FormatBytes(long bytes) => bytes switch
    {
        < 1024 => $"{bytes} B",
        < 1024 * 1024 => $"{bytes / 1024.0:F1} KB",
        < 1024 * 1024 * 1024 => $"{bytes / (1024.0 * 1024.0):F2} MB",
        _ => $"{bytes / (1024.0 * 1024.0 * 1024.0):F2} GB"
    };

    private static void RunOnUi(Action action)
    {
        if (Application.Current?.Dispatcher is { } d && !d.CheckAccess())
        {
            d.BeginInvoke(action);
        }
        else
        {
            action();
        }
    }
}
