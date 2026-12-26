using System.Windows;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Services;

namespace MarcMirror.Desktop.ViewModels;

/// <summary>
/// Root shell ViewModel controlling sidebar navigation, header status indicator,
/// and active view selection.
/// </summary>
public sealed partial class MainViewModel : ObservableObject
{
    private readonly SettingsService _settings;

    public DashboardViewModel Dashboard { get; }
    public ConnectionViewModel Connection { get; }
    public SettingsViewModel Settings { get; }
    public PerformanceViewModel Performance { get; }

    [ObservableProperty]
    private NavigationPage _currentPage;

    [ObservableProperty]
    private object? _currentView;

    [ObservableProperty]
    private string _headerStatusText = "Disconnected";

    [ObservableProperty]
    private ConnectionState _headerConnectionState = ConnectionState.Disconnected;

    public string AppVersion => "v1.0.0";

    public MainViewModel(
        SettingsService settings,
        ConnectionManager connectionManager,
        DashboardViewModel dashboard,
        ConnectionViewModel connection,
        SettingsViewModel settingsVm,
        PerformanceViewModel performance)
    {
        _settings = settings;
        Dashboard = dashboard;
        Connection = connection;
        Settings = settingsVm;
        Performance = performance;

        NavigateTo(_settings.Current.LastSelectedPage);

        connectionManager.ConnectionChanged += (_, info) =>
        {
            if (Application.Current?.Dispatcher is { } d && !d.CheckAccess())
            {
                d.BeginInvoke(() => UpdateHeader(info));
            }
            else
            {
                UpdateHeader(info);
            }
        };
    }

    private void UpdateHeader(ConnectionInfo info)
    {
        HeaderConnectionState = info.State;
        HeaderStatusText = info.State switch
        {
            ConnectionState.Connected => $"Connected • {info.ConnectedDevice?.Name ?? "Android"}",
            ConnectionState.Listening => $"Waiting :{info.Port}",
            ConnectionState.AwaitingConfirmation => "Confirm Device",
            ConnectionState.Connecting => "Connecting...",
            ConnectionState.Reconnecting => "Reconnecting...",
            ConnectionState.Error => "Error",
            _ => "Disconnected"
        };
    }

    [RelayCommand]
    private void NavigateTo(NavigationPage page)
    {
        CurrentPage = page;
        CurrentView = page switch
        {
            NavigationPage.Dashboard => Dashboard,
            NavigationPage.Connection => Connection,
            NavigationPage.DisplaySettings => Settings,
            NavigationPage.Performance => Performance,
            NavigationPage.About => new AboutMarker(),
            _ => Dashboard
        };

        _settings.Current.LastSelectedPage = page;
        _settings.Save();
    }

    [RelayCommand]
    private void OpenSettings() => NavigateTo(NavigationPage.DisplaySettings);
}

/// <summary>
/// Lightweight marker object mapped to AboutView via DataTemplate.
/// </summary>
public sealed class AboutMarker;
