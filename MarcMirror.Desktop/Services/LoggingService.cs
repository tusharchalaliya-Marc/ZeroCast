using System.Collections.Concurrent;
using System.IO;

namespace MarcMirror.Desktop.Services;

public enum LogLevel
{
    Debug,
    Info,
    Warn,
    Error
}

public sealed record LogEntry(
    DateTimeOffset Timestamp,
    LogLevel Level,
    string Message)
{
    public override string ToString() =>
        $"[{Timestamp:HH:mm:ss.fff}] [{Level,-5}] {Message}";
}

/// <summary>
/// Thread-safe logging service writing to an in-memory ring buffer (for UI inspection)
/// and a rolling daily log file under %LOCALAPPDATA%\MarcMirror\logs.
/// </summary>
public sealed class LoggingService : IDisposable
{
    private const int MaxMemoryEntries = 500;
    private readonly ConcurrentQueue<LogEntry> _entries = new();
    private readonly object _fileLock = new();
    private readonly string _logDirectory;
    private bool _isDisposed;

    public event EventHandler<LogEntry>? EntryWritten;

    public string LogDirectory => _logDirectory;

    public LoggingService(string? customLogDirectory = null)
    {
        _logDirectory = customLogDirectory ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "MarcMirror",
            "logs");

        try
        {
            Directory.CreateDirectory(_logDirectory);
        }
        catch
        {
            // Keep running even if disk logging directory cannot be created.
        }
    }

    public IReadOnlyList<LogEntry> GetRecentEntries() => [.. _entries];

    public void Debug(string message) => Write(LogLevel.Debug, message);
    public void Info(string message) => Write(LogLevel.Info, message);
    public void Warn(string message) => Write(LogLevel.Warn, message);
    public void Error(string message) => Write(LogLevel.Error, message);

    public void Write(LogLevel level, string message)
    {
        if (_isDisposed)
        {
            return;
        }

        var entry = new LogEntry(DateTimeOffset.UtcNow, level, message);
        _entries.Enqueue(entry);

        while (_entries.Count > MaxMemoryEntries && _entries.TryDequeue(out _))
        {
        }

        WriteToFile(entry);
        EntryWritten?.Invoke(this, entry);
    }

    private void WriteToFile(LogEntry entry)
    {
        try
        {
            var fileName = $"marcmirror-{entry.Timestamp:yyyy-MM-dd}.log";
            var fullPath = Path.Combine(_logDirectory, fileName);
            lock (_fileLock)
            {
                File.AppendAllText(fullPath, entry + Environment.NewLine);
            }
        }
        catch
        {
            // Logging must never crash the application.
        }
    }

    public void Dispose() => _isDisposed = true;
}
