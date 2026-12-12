using System;
using System.Collections.Generic;
using System.IO;
using Microsoft.Data.Sqlite;
using NotifyTodo.Models;

namespace NotifyTodo.Services;

/// <summary>
/// 本地待办存储 —— SQLite，表结构与 Android 版 todos 对齐（简化）。
/// 默认完全本地，不联网。
/// </summary>
public class TodoStore : IDisposable
{
    private readonly string _dbPath;
    private readonly SqliteConnection _conn;

    public TodoStore()
    {
        var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "NotifyTodo");
        Directory.CreateDirectory(dir);
        _dbPath = Path.Combine(dir, "notify_todo_local.db");
        _conn = new SqliteConnection($"Data Source={_dbPath}");
        _conn.Open();
        Init();
    }

    private void Init()
    {
        Exec(@"CREATE TABLE IF NOT EXISTS todos (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            title TEXT NOT NULL,
            priority TEXT NOT NULL DEFAULT 'low',
            due_at TEXT,
            location TEXT,
            description TEXT,
            task_type TEXT NOT NULL DEFAULT 'general',
            source TEXT NOT NULL DEFAULT 'manual',
            source_app TEXT NOT NULL DEFAULT 'other',
            status TEXT NOT NULL DEFAULT 'pending',
            created_at TEXT NOT NULL,
            completed_at TEXT,
            remind_enabled INTEGER NOT NULL DEFAULT 1
        )");
        Exec("CREATE INDEX IF NOT EXISTS idx_todos_status ON todos(status)");
        Exec("CREATE INDEX IF NOT EXISTS idx_todos_due ON todos(due_at)");
    }

    private void Exec(string sql)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = sql;
        cmd.ExecuteNonQuery();
    }

    public List<TodoItem> ListAll(bool includeDone = false)
    {
        var list = new List<TodoItem>();
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = includeDone
            ? "SELECT * FROM todos ORDER BY (due_at IS NULL OR due_at=''), due_at, id DESC"
            : "SELECT * FROM todos WHERE status='pending' ORDER BY (due_at IS NULL OR due_at=''), due_at, id DESC";
        using var r = cmd.ExecuteReader();
        while (r.Read()) list.Add(Read(r));
        return list;
    }

    public long Add(TodoItem item)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = @"INSERT INTO todos(title,priority,due_at,location,description,task_type,source,source_app,status,created_at,remind_enabled)
            VALUES(@title,@priority,@due,@loc,@desc,@type,@source,@app,@status,@created,@remind);
            SELECT last_insert_rowid();";
        Bind(cmd, item);
        return (long)cmd.ExecuteScalar()!;
    }

    public void Update(TodoItem item)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = @"UPDATE todos SET title=@title,priority=@priority,due_at=@due,location=@loc,
            description=@desc,task_type=@type,status=@status,completed_at=@completed WHERE id=@id";
        Bind(cmd, item);
        cmd.Parameters.AddWithValue("@id", item.Id);
        cmd.Parameters.AddWithValue("@completed", item.CompletedAt ?? "");
        cmd.ExecuteNonQuery();
    }

    public void MarkDone(long id)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = "UPDATE todos SET status='done', completed_at=@now WHERE id=@id";
        cmd.Parameters.AddWithValue("@now", DateTime.Now.ToString("yyyy-MM-ddTHH:mm:ss"));
        cmd.Parameters.AddWithValue("@id", id);
        cmd.ExecuteNonQuery();
    }

    public void MarkUndone(long id)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = "UPDATE todos SET status='pending', completed_at='' WHERE id=@id";
        cmd.Parameters.AddWithValue("@id", id);
        cmd.ExecuteNonQuery();
    }

    public void Delete(long id)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = "DELETE FROM todos WHERE id=@id";
        cmd.Parameters.AddWithValue("@id", id);
        cmd.ExecuteNonQuery();
    }

    public void ClearAll()
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = "DELETE FROM todos";
        cmd.ExecuteNonQuery();
    }

    public int CountPending()
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = "SELECT COUNT(*) FROM todos WHERE status='pending'";
        return Convert.ToInt32(cmd.ExecuteScalar());
    }

    private static void Bind(SqliteCommand cmd, TodoItem item)
    {
        cmd.Parameters.AddWithValue("@title", item.Title);
        cmd.Parameters.AddWithValue("@priority", item.Priority);
        cmd.Parameters.AddWithValue("@due", item.DueAt ?? "");
        cmd.Parameters.AddWithValue("@loc", item.Location ?? "");
        cmd.Parameters.AddWithValue("@desc", item.Description ?? "");
        cmd.Parameters.AddWithValue("@type", item.TaskType);
        cmd.Parameters.AddWithValue("@source", item.Source);
        cmd.Parameters.AddWithValue("@app", item.SourceApp);
        cmd.Parameters.AddWithValue("@status", item.Status);
        cmd.Parameters.AddWithValue("@created", string.IsNullOrEmpty(item.CreatedAt)
            ? DateTime.Now.ToString("yyyy-MM-ddTHH:mm:ss") : item.CreatedAt);
        cmd.Parameters.AddWithValue("@remind", item.RemindEnabled ? 1 : 0);
    }

    private static TodoItem Read(SqliteDataReader r) => new()
    {
        Id = r.GetInt64(r.GetOrdinal("id")),
        Title = r.GetString(r.GetOrdinal("title")),
        Priority = r.IsDBNull(r.GetOrdinal("priority")) ? "low" : r.GetString(r.GetOrdinal("priority")),
        DueAt = r.IsDBNull(r.GetOrdinal("due_at")) ? "" : r.GetString(r.GetOrdinal("due_at")),
        Location = r.IsDBNull(r.GetOrdinal("location")) ? "" : r.GetString(r.GetOrdinal("location")),
        Description = r.IsDBNull(r.GetOrdinal("description")) ? "" : r.GetString(r.GetOrdinal("description")),
        TaskType = r.IsDBNull(r.GetOrdinal("task_type")) ? "general" : r.GetString(r.GetOrdinal("task_type")),
        Source = r.IsDBNull(r.GetOrdinal("source")) ? "manual" : r.GetString(r.GetOrdinal("source")),
        SourceApp = r.IsDBNull(r.GetOrdinal("source_app")) ? "other" : r.GetString(r.GetOrdinal("source_app")),
        Status = r.IsDBNull(r.GetOrdinal("status")) ? "pending" : r.GetString(r.GetOrdinal("status")),
        CreatedAt = r.IsDBNull(r.GetOrdinal("created_at")) ? "" : r.GetString(r.GetOrdinal("created_at")),
        CompletedAt = r.IsDBNull(r.GetOrdinal("completed_at")) ? "" : r.GetString(r.GetOrdinal("completed_at")),
        RemindEnabled = r.GetInt32(r.GetOrdinal("remind_enabled")) == 1
    };

    public void Dispose() => _conn.Dispose();
}
