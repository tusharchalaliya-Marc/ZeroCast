using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;
using MarcMirror.Desktop.Configuration;

namespace MarcMirror.Desktop.Services;

/// <summary>
/// Persists and loads <see cref="AppSettings"/> as JSON in %LOCALAPPDATA%\MarcMirror\settings.json.
/// Handles missing, unreadable, or corrupted JSON files safely by backing up the corrupt file
/// and restoring sanitized defaults.
/// </summary>
public sealed class SettingsService
{
    private readonly LoggingService _logger;
    private readonly string _settingsPath;
    private readonly JsonSerializerOptions _jsonOptions = new()
    {
        WriteIndented = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        Converters = { new JsonStringEnumConverter() }
    };

    public string SettingsFilePath => _settingsPath;
    public AppSettings Current { get; private set; } = new();

    public SettingsService(LoggingService logger, string? customSettingsPath = null)
    {
        _logger = logger ?? throw new ArgumentNullException(nameof(logger));
        _settingsPath = customSettingsPath ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "MarcMirror",
            "settings.json");
    }

    public AppSettings Load()
    {
        try
        {
            if (!File.Exists(_settingsPath))
            {
                _logger.Info($"Settings file not found at {_settingsPath}. Creating defaults.");
                Current = new AppSettings().Sanitize();
                Save(Current);
                return Current;
            }

            var json = File.ReadAllText(_settingsPath);
            if (string.IsNullOrWhiteSpace(json))
            {
                _logger.Warn("Settings file was empty. Restoring defaults.");
                Current = new AppSettings().Sanitize();
                Save(Current);
                return Current;
            }

            var loaded = JsonSerializer.Deserialize<AppSettings>(json, _jsonOptions);
            Current = (loaded ?? new AppSettings()).Sanitize();
            _logger.Info($"Loaded settings from {_settingsPath}.");
            return Current;
        }
        catch (Exception ex) when (ex is JsonException or IOException or UnauthorizedAccessException)
        {
            _logger.Error($"Failed to read settings file ({ex.Message}). Backing up and resetting to defaults.");
            TryBackupCorruptFile();
            Current = new AppSettings().Sanitize();
            Save(Current);
            return Current;
        }
    }

    public void Save(AppSettings? settings = null)
    {
        var target = (settings ?? Current).Sanitize();
        Current = target;

        try
        {
            var directory = Path.GetDirectoryName(_settingsPath);
            if (!string.IsNullOrWhiteSpace(directory))
            {
                Directory.CreateDirectory(directory);
            }

            var json = JsonSerializer.Serialize(target, _jsonOptions);
            var tempPath = _settingsPath + ".tmp";
            File.WriteAllText(tempPath, json);
            File.Move(tempPath, _settingsPath, overwrite: true);
        }
        catch (Exception ex)
        {
            _logger.Error($"Failed to save settings to {_settingsPath}: {ex.Message}");
        }
    }

    private void TryBackupCorruptFile()
    {
        try
        {
            if (File.Exists(_settingsPath))
            {
                var backupPath = $"{_settingsPath}.corrupt-{DateTimeOffset.UtcNow:yyyyMMddHHmmss}.bak";
                File.Copy(_settingsPath, backupPath, overwrite: true);
                _logger.Warn($"Backed up corrupt settings file to {backupPath}.");
            }
        }
        catch (Exception ex)
        {
            _logger.Warn($"Could not back up corrupt settings file: {ex.Message}");
        }
    }
}
