use std::fs::{self, File};
use std::io::{IsTerminal, Read, Seek, SeekFrom, Write};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant, SystemTime};

use serde_json::json;

use crate::daemon::{cleanup_old_self_binary, read_pid, spawn_appcds_warmup};
use crate::http::check_health;
use crate::paths::{
    find_in_path, find_java, find_rg, find_valid_appcds_archive, pid_file_path, pid_meta_path,
    read_auth_token, resolve_install_dir, resolve_jar, resolve_version,
};
use crate::proc::is_pid_running;
use crate::version::normalize_version;

const DEFAULT_RELEASE_BASE: &str = "https://nebflow-releases.oss-cn-hangzhou.aliyuncs.com";

const DEFAULT_TAIL_LINES: usize = 50;
const MAX_TAIL_LINES: usize = 10_000;
const BLOCK_BYTES: usize = 64 * 1024;
const MAX_TAIL_BYTES: usize = 32 * 1024 * 1024;
const MAX_LIST_ENTRIES: usize = 500;

pub fn cmd_help(version: &str) -> i32 {
    println!(
        "Stand {version} — fast native CLI\n\
         \n\
         Usage: stand [global options] <command> [subcommand] [args...]\n\
         \n\
         Global options:\n\
           --home <dir>       Override data root (STAND_HOME / STAND_DATA_DIR)\n\
           --port <port>      Override gateway port\n\
           --json             Output machine-readable JSON\n\
           --quiet            Minimize output\n\
           --no-browser       Do not open browser on start\n\
           -V, --version      Show version\n\
           -h, --help         Show help\n\
         \n\
         Native fast commands:\n\
           version            Show Stand version\n\
           help               Show this help\n\
           start              Start the Gateway daemon\n\
           stop               Stop the running Gateway (--force, --tree)\n\
           restart            Restart the Gateway (--hot, --inline, --force, --tree)\n\
           status             Check if Gateway is running\n\
           health             Show health readings (self / gateway / dependencies)\n\
           logs               Locate and read log files (path | list | tail)\n\
           doctor             Diagnose environment and configuration (--fix)\n\
           update             Check or install Stand updates (--beta, --dry-run)\n\
           config path        Show active configuration file path\n\
           secrets            List or inspect secret metadata (list | show)\n\
         \n\
         Other commands (recall, config validate/get/set, secrets meta, chat, etc.)\n\
         are forwarded seamlessly to the Stand JVM."
    );
    0
}

fn pick_default_log_file(logs_dir: &Path) -> PathBuf {
    let stand_log = logs_dir.join("stand.log");
    if stand_log.is_file() {
        return stand_log;
    }
    let daemon_out = logs_dir.join("daemon.out");
    if daemon_out.is_file() {
        return daemon_out;
    }
    stand_log
}

fn tail_lines_reverse(path: &Path, max_lines: usize) -> Result<Vec<String>, String> {
    let mut file = File::open(path).map_err(|e| format!("open {}: {e}", path.display()))?;
    let len = file
        .metadata()
        .map_err(|e| format!("stat {}: {e}", path.display()))?
        .len();
    if len == 0 {
        return Ok(Vec::new());
    }

    let mut pos = len;
    let mut collected_bytes = 0usize;
    let mut chunks: Vec<Vec<u8>> = Vec::new();
    let mut newline_count = 0usize;

    while pos > 0 && newline_count <= max_lines && collected_bytes < MAX_TAIL_BYTES {
        let to_read = (pos as usize).min(BLOCK_BYTES);
        pos -= to_read as u64;
        file.seek(SeekFrom::Start(pos))
            .map_err(|e| format!("seek {}: {e}", path.display()))?;
        let mut buf = vec![0u8; to_read];
        file.read_exact(&mut buf)
            .map_err(|e| format!("read {}: {e}", path.display()))?;
        newline_count += buf.iter().filter(|&&b| b == b'\n').count();
        collected_bytes += to_read;
        chunks.push(buf);
    }

    chunks.reverse();
    let mut combined = Vec::with_capacity(collected_bytes);
    for c in chunks {
        combined.extend_from_slice(&c);
    }

    let text = String::from_utf8_lossy(&combined);
    let mut lines: Vec<String> = text.lines().map(|l| l.to_string()).collect();
    if pos > 0 && !lines.is_empty() {
        // First line may be partial if we didn't reach byte 0.
        lines.remove(0);
    }
    if lines.len() > max_lines {
        let drop_n = lines.len() - max_lines;
        lines.drain(0..drop_n);
    }
    Ok(lines)
}

pub fn cmd_logs(data_root: &Path, args: &[String], json_out: bool) -> i32 {
    let logs_dir = data_root.join("logs");

    let mut sub = "tail";
    let mut idx = 0usize;
    if let Some(first) = args.first() {
        match first.as_str() {
            "path" | "list" | "tail" => {
                sub = first.as_str();
                idx = 1;
            }
            _ => {}
        }
    }

    let mut n_lines = DEFAULT_TAIL_LINES;
    let mut grep_pat: Option<String> = None;
    let mut file_override: Option<String> = None;
    let mut follow = false;

    let mut i = idx;
    while i < args.len() {
        match args[i].as_str() {
            "-n" | "--lines" => {
                if i + 1 < args.len() {
                    if let Ok(n) = args[i + 1].parse::<usize>() {
                        n_lines = n.clamp(1, MAX_TAIL_LINES);
                    }
                    i += 2;
                } else {
                    i += 1;
                }
            }
            "--grep" => {
                if i + 1 < args.len() {
                    grep_pat = Some(args[i + 1].clone());
                    i += 2;
                } else {
                    i += 1;
                }
            }
            "-f" | "--file" => {
                if i + 1 < args.len() {
                    file_override = Some(args[i + 1].clone());
                    i += 2;
                } else {
                    i += 1;
                }
            }
            "--follow" => {
                follow = true;
                i += 1;
            }
            _ => {
                i += 1;
            }
        }
    }

    match sub {
        "path" => {
            if json_out {
                println!("{}", json!({"path": logs_dir.display().to_string()}));
            } else {
                println!("{}", logs_dir.display());
            }
            0
        }
        "list" => {
            if !logs_dir.is_dir() {
                if json_out {
                    println!("{}", json!({"files": []}));
                } else {
                    println!("(no logs directory at {})", logs_dir.display());
                }
                return 0;
            }
            let mut entries: Vec<(SystemTime, String, u64)> = fs::read_dir(&logs_dir)
                .into_iter()
                .flatten()
                .flatten()
                .filter_map(|e| {
                    let meta = e.metadata().ok()?;
                    if !meta.is_file() {
                        return None;
                    }
                    let mtime = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
                    let name = e.file_name().to_string_lossy().to_string();
                    Some((mtime, name, meta.len()))
                })
                .collect();
            entries.sort_by_key(|a| std::cmp::Reverse(a.0));
            let truncated = entries.len() > MAX_LIST_ENTRIES;
            entries.truncate(MAX_LIST_ENTRIES);

            if json_out {
                let items: Vec<_> = entries
                    .iter()
                    .map(|(_, name, size)| json!({"name": name, "bytes": size}))
                    .collect();
                println!("{}", json!({"dir": logs_dir.display().to_string(), "files": items, "truncated": truncated}));
            } else {
                for (_, name, size) in &entries {
                    println!("{name}\t{size} B");
                }
                if truncated {
                    println!("... (truncated at {MAX_LIST_ENTRIES} entries)");
                }
            }
            0
        }
        _ => {
            let target = match file_override {
                Some(f) => {
                    let p = PathBuf::from(&f);
                    if p.is_absolute() {
                        p
                    } else {
                        logs_dir.join(p)
                    }
                }
                None => pick_default_log_file(&logs_dir),
            };

            if !target.is_file() {
                eprintln!("Log file not found: {}", target.display());
                return 1;
            }

            let lines = match tail_lines_reverse(&target, n_lines) {
                Ok(l) => l,
                Err(e) => {
                    eprintln!("{e}");
                    return 1;
                }
            };

            let filtered: Vec<String> = match &grep_pat {
                Some(pat) => lines.into_iter().filter(|l| l.contains(pat)).collect(),
                None => lines,
            };

            if json_out && !follow {
                println!(
                    "{}",
                    json!({
                        "file": target.display().to_string(),
                        "lines": filtered,
                    })
                );
                return 0;
            }

            for line in &filtered {
                println!("{line}");
            }

            if follow {
                let mut pos = fs::metadata(&target).map(|m| m.len()).unwrap_or(0);
                loop {
                    std::thread::sleep(Duration::from_millis(200));
                    let Ok(meta) = fs::metadata(&target) else {
                        continue;
                    };
                    let len = meta.len();
                    if len < pos {
                        pos = 0;
                    }
                    if len > pos {
                        if let Ok(mut f) = File::open(&target) {
                            if f.seek(SeekFrom::Start(pos)).is_ok() {
                                let mut buf = vec![0u8; (len - pos) as usize];
                                if f.read_exact(&mut buf).is_ok() {
                                    if let Some(last_nl) = buf.iter().rposition(|&b| b == b'\n') {
                                        let text = String::from_utf8_lossy(&buf[..=last_nl]);
                                        for line in text.lines() {
                                            if let Some(pat) = &grep_pat {
                                                if !line.contains(pat) {
                                                    continue;
                                                }
                                            }
                                            println!("{line}");
                                        }
                                        pos += (last_nl + 1) as u64;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            0
        }
    }
}

pub fn cmd_doctor(data_root: &Path, port: u16, args: &[String], json_out: bool) -> i32 {
    let fix = args.iter().any(|a| a == "--fix" || a == "-f");
    let version = resolve_version();
    let install_dir = resolve_install_dir();
    let mut checks: Vec<serde_json::Value> = Vec::new();
    let mut fixes: Vec<String> = Vec::new();

    // 1. Java
    let java_opt = find_java();
    if let Some(ref java_exe) = java_opt {
        let ver_out = Command::new(java_exe).arg("-version").output();
        let ver_str = ver_out
            .ok()
            .and_then(|o| {
                let s = String::from_utf8_lossy(&o.stderr).to_string();
                s.lines().next().map(|l| l.trim().to_string())
            })
            .unwrap_or_else(|| "detected".to_string());
        checks.push(json!({
            "name": "Java",
            "ok": true,
            "detail": format!("{} ({ver_str})", java_exe.display()),
            "hint": ""
        }));
    } else {
        checks.push(json!({
            "name": "Java",
            "ok": false,
            "detail": "Java 21+ not found",
            "hint": "Install Temurin JDK 21 or set JAVA_HOME / STAND_JAVA"
        }));
    }

    // 2. Assembly JAR
    let jar_opt = resolve_jar();
    if let Some(ref jar) = jar_opt {
        checks.push(json!({
            "name": "JAR",
            "ok": true,
            "detail": jar.display().to_string(),
            "hint": ""
        }));
    } else {
        checks.push(json!({
            "name": "JAR",
            "ok": false,
            "detail": format!("stand-assembly-*.jar not found in {}", install_dir.display()),
            "hint": "Run 'stand update' or reinstall Stand"
        }));
    }

    // 3. AppCDS
    if let (Some(ref jar), Some(ref java)) = (&jar_opt, &java_opt) {
        if let Some(jsa) = find_valid_appcds_archive(&install_dir, &version, jar, java) {
            checks.push(json!({
                "name": "AppCDS",
                "ok": true,
                "detail": format!("active ({})", jsa.display()),
                "hint": ""
            }));
        } else {
            if fix {
                spawn_appcds_warmup(&install_dir, &version, jar, java);
                fixes.push(format!("Triggered background AppCDS warmup for {version}"));
            }
            checks.push(json!({
                "name": "AppCDS",
                "ok": true,
                "detail": "not warmed yet (will warm in background on next start)",
                "hint": ""
            }));
        }
    }

    // 4. Config
    let cfg_path = if data_root.join("stand.json").is_file() {
        data_root.join("stand.json")
    } else if data_root.join("nebflow.json").is_file() {
        data_root.join("nebflow.json")
    } else {
        data_root.join("stand.json")
    };
    if cfg_path.is_file() {
        match fs::read_to_string(&cfg_path)
            .ok()
            .and_then(|s| serde_json::from_str::<serde_json::Value>(&s).ok())
        {
            Some(_) => checks.push(json!({
                "name": "Config",
                "ok": true,
                "detail": cfg_path.display().to_string(),
                "hint": ""
            })),
            None => checks.push(json!({
                "name": "Config",
                "ok": false,
                "detail": format!("invalid JSON in {}", cfg_path.display()),
                "hint": "Fix JSON syntax in config file"
            })),
        }
    } else if fix {
        let _ = fs::create_dir_all(data_root);
        if fs::write(&cfg_path, "{}\n").is_ok() {
            fixes.push(format!("Created {}", cfg_path.display()));
            checks.push(json!({
                "name": "Config",
                "ok": true,
                "detail": format!("created {}", cfg_path.display()),
                "hint": ""
            }));
        }
    } else {
        checks.push(json!({
            "name": "Config",
            "ok": false,
            "detail": format!("missing {}", cfg_path.display()),
            "hint": "Run 'stand doctor --fix' to create default config"
        }));
    }

    // 5. Auth
    let auth_path = data_root.join("auth.json");
    let auth_ok = auth_path.is_file() && read_auth_token(data_root).is_some();
    checks.push(json!({
        "name": "Auth",
        "ok": auth_ok,
        "detail": if auth_ok { auth_path.display().to_string() } else { "auth.json missing (created on first start)".to_string() },
        "hint": if auth_ok { "" } else { "Run 'stand start' to initialize auth token" }
    }));

    // 6. Gateway & Port
    let pid_opt = read_pid(data_root);
    let pid_running = pid_opt.map(is_pid_running).unwrap_or(false);
    let token = read_auth_token(data_root);
    let health = check_health(port, token.as_deref(), Duration::from_millis(150));
    if let Some(ref h) = health {
        let phase = h.phase.as_deref().unwrap_or("ready");
        checks.push(json!({
            "name": "Gateway",
            "ok": true,
            "detail": format!("running (port {port}, phase {phase})"),
            "hint": ""
        }));
    } else if pid_running {
        checks.push(json!({
            "name": "Gateway",
            "ok": false,
            "detail": format!("pid {} alive but /api/health unreachable on port {port}", pid_opt.unwrap()),
            "hint": "Check logs with 'stand logs tail'"
        }));
    } else {
        if pid_opt.is_some() && fix {
            let _ = fs::remove_file(pid_file_path(data_root));
            let _ = fs::remove_file(pid_meta_path(data_root));
            fixes.push("Removed stale .pid / .pid.meta files".to_string());
        }
        checks.push(json!({
            "name": "Gateway",
            "ok": true,
            "detail": "not running",
            "hint": ""
        }));
        let port_free = TcpListener::bind(("127.0.0.1", port)).is_ok();
        checks.push(json!({
            "name": "Port",
            "ok": port_free,
            "detail": if port_free { format!("port {port} is available") } else { format!("port {port} is already in use") },
            "hint": if port_free { "" } else { "Use --port <port> or stop the process using this port" }
        }));
    }

    // 7. Sessions & Logs dirs
    for (name, sub) in [("Sessions", "sessions"), ("Logs", "logs")] {
        let dir = data_root.join(sub);
        if dir.is_dir() {
            checks.push(json!({
                "name": name,
                "ok": true,
                "detail": dir.display().to_string(),
                "hint": ""
            }));
        } else if fix && fs::create_dir_all(&dir).is_ok() {
            fixes.push(format!("Created {}", dir.display()));
            checks.push(json!({
                "name": name,
                "ok": true,
                "detail": format!("created {}", dir.display()),
                "hint": ""
            }));
        } else {
            checks.push(json!({
                "name": name,
                "ok": false,
                "detail": format!("missing {}", dir.display()),
                "hint": "Run 'stand doctor --fix'"
            }));
        }
    }

    // 8. Ripgrep & Platform
    let rg_opt = find_rg(&install_dir);
    checks.push(json!({
        "name": "Ripgrep",
        "ok": rg_opt.is_some(),
        "detail": rg_opt.as_ref().map(|p| p.display().to_string()).unwrap_or_else(|| "rg not found".to_string()),
        "hint": if rg_opt.is_some() { "" } else { "Install ripgrep or run install script" }
    }));

    #[cfg(windows)]
    {
        let bash_opt = find_in_path("bash.exe").or_else(|| {
            let p = PathBuf::from(r"C:\Program Files\Git\bin\bash.exe");
            p.is_file().then_some(p)
        });
        checks.push(json!({
            "name": "Platform",
            "ok": bash_opt.is_some(),
            "detail": bash_opt.as_ref().map(|p| format!("Git Bash: {}", p.display())).unwrap_or_else(|| "Git Bash not found".to_string()),
            "hint": if bash_opt.is_some() { "" } else { "Install Git for Windows" }
        }));
    }

    if json_out {
        println!(
            "{}",
            json!({
                "version": version,
                "checks": checks,
                "fixes": fixes,
            })
        );
    } else {
        println!("Stand {version} — diagnostics\n");
        for c in &checks {
            let ok = c.get("ok").and_then(|v| v.as_bool()).unwrap_or(false);
            let name = c.get("name").and_then(|v| v.as_str()).unwrap_or("");
            let detail = c.get("detail").and_then(|v| v.as_str()).unwrap_or("");
            let hint = c.get("hint").and_then(|v| v.as_str()).unwrap_or("");
            let mark = if ok { "✓" } else { "✗" };
            println!("  {mark} {name}: {detail}");
            if !hint.is_empty() {
                println!("     -> {hint}");
            }
        }
        if !fixes.is_empty() {
            println!("\nFixes applied:");
            for f in &fixes {
                println!("  ✓ {f}");
            }
        }
    }
    0
}

fn release_base_url() -> String {
    std::env::var("STAND_RELEASE_BASE")
        .ok()
        .map(|s| s.trim().trim_end_matches('/').to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| DEFAULT_RELEASE_BASE.to_string())
}

fn http_fetch_text(url: &str) -> Result<String, String> {
    if let Some(curl) = find_in_path(if cfg!(windows) { "curl.exe" } else { "curl" }) {
        let out = Command::new(curl)
            .args(["-fsSL", "--connect-timeout", "10", "--max-time", "30", url])
            .output()
            .map_err(|e| format!("curl failed: {e}"))?;
        if out.status.success() {
            return Ok(String::from_utf8_lossy(&out.stdout).to_string());
        }
    }
    #[cfg(windows)]
    {
        let ps_cmd = format!(
            "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; (Invoke-WebRequest -UseBasicParsing -Uri '{}' -TimeoutSec 30).Content",
            url.replace('\'', "''")
        );
        let out = Command::new("powershell")
            .args(["-NoProfile", "-NonInteractive", "-Command", &ps_cmd])
            .output()
            .map_err(|e| format!("powershell failed: {e}"))?;
        if out.status.success() {
            return Ok(String::from_utf8_lossy(&out.stdout).to_string());
        }
        Err(String::from_utf8_lossy(&out.stderr).trim().to_string())
    }
    #[cfg(not(windows))]
    Err(format!("failed to fetch {url}"))
}

fn http_probe_content_length(url: &str) -> Option<u64> {
    let curl = find_in_path(if cfg!(windows) { "curl.exe" } else { "curl" })?;
    let out = Command::new(curl)
        .args(["-fsSLI", "--connect-timeout", "5", "--max-time", "10", url])
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let headers = String::from_utf8_lossy(&out.stdout);
    headers
        .lines()
        .filter_map(|line| {
            let (k, v) = line.split_once(':')?;
            if k.trim().eq_ignore_ascii_case("content-length") {
                v.trim().parse::<u64>().ok()
            } else {
                None
            }
        })
        .next_back()
}

fn http_download_file(url: &str, dest: &Path) -> Result<(), String> {
    http_download_file_with_progress(url, dest, None, |_, _, _| {})
}

fn http_download_file_with_progress<F>(
    url: &str,
    dest: &Path,
    total_hint: Option<u64>,
    mut on_progress: F,
) -> Result<(), String>
where
    F: FnMut(u64, Option<u64>, u64),
{
    if let Some(parent) = dest.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let _ = fs::remove_file(dest);
    let total_bytes = total_hint.or_else(|| http_probe_content_length(url));
    let start = Instant::now();

    if let Some(curl) = find_in_path(if cfg!(windows) { "curl.exe" } else { "curl" }) {
        let mut child = Command::new(curl)
            .args([
                "-fsSL",
                "--connect-timeout",
                "15",
                "--max-time",
                "300",
                "-o",
                &dest.to_string_lossy(),
                url,
            ])
            .stdout(Stdio::null())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| format!("curl failed: {e}"))?;

        on_progress(0, total_bytes, 0);
        loop {
            match child.try_wait() {
                Ok(Some(status)) => {
                    let final_bytes = fs::metadata(dest).map(|m| m.len()).unwrap_or(0);
                    let elapsed = start.elapsed().as_secs_f64().max(0.001);
                    let speed = (final_bytes as f64 / elapsed) as u64;
                    if status.success() {
                        on_progress(final_bytes, total_bytes.or(Some(final_bytes)), speed);
                        return Ok(());
                    }
                    let mut err_buf = String::new();
                    if let Some(mut stderr) = child.stderr.take() {
                        let _ = stderr.read_to_string(&mut err_buf);
                    }
                    let msg = err_buf.trim().to_string();
                    return Err(if msg.is_empty() {
                        format!("curl exited with status {status}")
                    } else {
                        msg
                    });
                }
                Ok(None) => {
                    let bytes = fs::metadata(dest).map(|m| m.len()).unwrap_or(0);
                    let elapsed = start.elapsed().as_secs_f64().max(0.001);
                    let speed = (bytes as f64 / elapsed) as u64;
                    on_progress(bytes, total_bytes, speed);
                    std::thread::sleep(Duration::from_millis(80));
                }
                Err(e) => return Err(format!("curl wait failed: {e}")),
            }
        }
    }
    #[cfg(windows)]
    {
        let ps_cmd = format!(
            "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; Invoke-WebRequest -UseBasicParsing -Uri '{}' -OutFile '{}' -TimeoutSec 300",
            url.replace('\'', "''"),
            dest.to_string_lossy().replace('\'', "''")
        );
        let mut child = Command::new("powershell")
            .args(["-NoProfile", "-NonInteractive", "-Command", &ps_cmd])
            .stdout(Stdio::null())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| format!("powershell failed: {e}"))?;
        on_progress(0, total_bytes, 0);
        loop {
            match child.try_wait() {
                Ok(Some(status)) => {
                    let final_bytes = fs::metadata(dest).map(|m| m.len()).unwrap_or(0);
                    let elapsed = start.elapsed().as_secs_f64().max(0.001);
                    let speed = (final_bytes as f64 / elapsed) as u64;
                    if status.success() {
                        on_progress(final_bytes, total_bytes.or(Some(final_bytes)), speed);
                        return Ok(());
                    }
                    let mut err_buf = String::new();
                    if let Some(mut stderr) = child.stderr.take() {
                        let _ = stderr.read_to_string(&mut err_buf);
                    }
                    return Err(err_buf.trim().to_string());
                }
                Ok(None) => {
                    let bytes = fs::metadata(dest).map(|m| m.len()).unwrap_or(0);
                    let elapsed = start.elapsed().as_secs_f64().max(0.001);
                    let speed = (bytes as f64 / elapsed) as u64;
                    on_progress(bytes, total_bytes, speed);
                    std::thread::sleep(Duration::from_millis(80));
                }
                Err(e) => return Err(format!("powershell wait failed: {e}")),
            }
        }
    }
    #[cfg(not(windows))]
    Err(format!("failed to download {url}"))
}

fn platform_cli_asset_name() -> Option<&'static str> {
    #[cfg(all(target_os = "windows", target_arch = "x86_64"))]
    {
        Some("stand-cli-windows-x64.exe")
    }
    #[cfg(all(target_os = "macos", target_arch = "aarch64"))]
    {
        Some("stand-cli-macos-arm64")
    }
    #[cfg(all(target_os = "macos", target_arch = "x86_64"))]
    {
        Some("stand-cli-macos-x64")
    }
    #[cfg(all(target_os = "linux", target_arch = "x86_64"))]
    {
        Some("stand-cli-linux-x64")
    }
    #[cfg(not(any(
        all(target_os = "windows", target_arch = "x86_64"),
        all(target_os = "macos", target_arch = "aarch64"),
        all(target_os = "macos", target_arch = "x86_64"),
        all(target_os = "linux", target_arch = "x86_64")
    )))]
    {
        None
    }
}

fn replace_self_binary(new_bin: &Path) -> Result<(), String> {
    let exe = std::env::current_exe().map_err(|e| format!("current_exe: {e}"))?;
    let mut old_os = exe.as_os_str().to_os_string();
    old_os.push(".old");
    let old_path = PathBuf::from(old_os);
    let _ = fs::remove_file(&old_path);
    if exe.exists() {
        fs::rename(&exe, &old_path)
            .map_err(|e| format!("rename running binary to .old: {e}"))?;
    }
    if let Err(e) = fs::rename(new_bin, &exe) {
        let _ = fs::rename(&old_path, &exe);
        return Err(format!("move new binary into place: {e}"));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if let Ok(meta) = fs::metadata(&exe) {
            let mut perms = meta.permissions();
            perms.set_mode(0o755);
            let _ = fs::set_permissions(&exe, perms);
        }
        let _ = fs::remove_file(&old_path);
    }
    Ok(())
}

fn resolve_update_channel(
    channel_arg: Option<&str>,
    beta_flag: bool,
    stable_flag: bool,
    current: &str,
) -> Result<&'static str, String> {
    if let Some(ch) = channel_arg {
        match ch.to_ascii_lowercase().as_str() {
            "stable" => Ok("stable"),
            "beta" => Ok("beta"),
            other => Err(format!(
                "Invalid --channel '{other}': expected 'stable' or 'beta'"
            )),
        }
    } else if beta_flag {
        Ok("beta")
    } else if stable_flag {
        Ok("stable")
    } else if current.contains("-beta.") {
        Ok("beta")
    } else {
        Ok("stable")
    }
}

fn render_progress_bar(percent: f64, width: usize) -> String {
    let clamped = percent.clamp(0.0, 100.0);
    let filled = ((clamped / 100.0) * width as f64).round() as usize;
    let filled = filled.min(width);
    let empty = width.saturating_sub(filled);
    if filled > 0 && filled < width {
        format!(
            "[{}>{}{}]",
            "=".repeat(filled.saturating_sub(1)),
            "",
            " ".repeat(empty)
        )
    } else {
        format!("[{}{}]", "=".repeat(filled), " ".repeat(empty))
    }
}

fn format_bytes_human(bytes: u64) -> String {
    if bytes < 1024 {
        format!("{bytes} B")
    } else if bytes < 1024 * 1024 {
        format!("{:.1} KB", bytes as f64 / 1024.0)
    } else {
        format!("{:.1} MB", bytes as f64 / (1024.0 * 1024.0))
    }
}

fn format_speed_human(bps: u64) -> String {
    if bps < 1024 {
        format!("{bps} B/s")
    } else if bps < 1024 * 1024 {
        format!("{:.1} KB/s", bps as f64 / 1024.0)
    } else {
        format!("{:.1} MB/s", bps as f64 / (1024.0 * 1024.0))
    }
}

struct UpdateManifestInfo {
    version: String,
    jar_url: Option<String>,
    jar_size_bytes: Option<u64>,
}

fn fetch_update_target(base: &str, channel: &str) -> Result<UpdateManifestInfo, String> {
    let manifest_url = if channel == "beta" {
        format!("{base}/manifest-beta.json")
    } else {
        format!("{base}/manifest.json")
    };
    if let Ok(raw) = http_fetch_text(&manifest_url) {
        if let Ok(v) = serde_json::from_str::<serde_json::Value>(&raw) {
            if let Some(ver) = v.get("version").and_then(|x| x.as_str()) {
                let clean = normalize_version(ver);
                if !clean.is_empty() {
                    let jar_obj = v.get("artifacts").and_then(|a| a.get("jar"));
                    let jar_url = jar_obj
                        .and_then(|j| j.get("url"))
                        .and_then(|u| u.as_str())
                        .map(|s| s.trim().to_string())
                        .filter(|s| !s.is_empty());
                    let jar_size_bytes = jar_obj
                        .and_then(|j| j.get("sizeBytes"))
                        .and_then(|n| n.as_u64())
                        .filter(|n| *n > 0);
                    return Ok(UpdateManifestInfo {
                        version: clean,
                        jar_url,
                        jar_size_bytes,
                    });
                }
            }
        }
    }

    let pointer_url = if channel == "beta" {
        format!("{base}/latest-beta-version.txt")
    } else {
        format!("{base}/latest-version.txt")
    };
    let latest_raw = http_fetch_text(&pointer_url)
        .map_err(|e| format!("Failed to check {channel} version from {pointer_url}: {e}"))?;
    let latest = normalize_version(&latest_raw);
    if latest.is_empty() {
        return Err(format!("Empty version pointer returned from {pointer_url}"));
    }
    Ok(UpdateManifestInfo {
        version: latest,
        jar_url: None,
        jar_size_bytes: None,
    })
}

fn fail_update(
    json_out: bool,
    channel: &str,
    current: &str,
    latest: Option<&str>,
    failed_step: &str,
    error: &str,
) -> i32 {
    if json_out {
        println!(
            "{}",
            json!({
                "ok": false,
                "updated": false,
                "channel": channel,
                "current": current,
                "latest": latest,
                "step": "failed",
                "failedStep": failed_step,
                "error": error
            })
        );
    } else {
        eprintln!("FAILED at step [{failed_step}]: {error}");
    }
    1
}

pub fn cmd_update(args: &[String], raw_args: &[String], json_out: bool) -> i32 {
    cleanup_old_self_binary();
    let started_at = Instant::now();

    let mut beta = false;
    let mut stable = false;
    let mut channel_arg: Option<String> = None;
    let mut dry_run = false;
    let mut i = 0usize;
    while i < args.len() {
        match args[i].as_str() {
            "-b" | "--beta" => beta = true,
            "--stable" => stable = true,
            "--dry-run" => dry_run = true,
            "-c" | "--channel" => {
                if i + 1 >= args.len() {
                    eprintln!("Missing value for {}", args[i]);
                    return 1;
                }
                i += 1;
                channel_arg = Some(args[i].clone());
            }
            "-d" | "--device" | "--from" | "--stage-only" => {
                return cmd_passthrough(raw_args);
            }
            _ => {}
        }
        i += 1;
    }

    let current = resolve_version();
    let channel = match resolve_update_channel(channel_arg.as_deref(), beta, stable, &current) {
        Ok(c) => c,
        Err(e) => {
            if json_out {
                println!(
                    "{}",
                    json!({"ok": false, "updated": false, "step": "failed", "failedStep": "checking", "error": e})
                );
            } else {
                eprintln!("{e}");
            }
            return 1;
        }
    };

    let base = release_base_url();
    if !json_out && !dry_run {
        println!("[1/6] Checking {channel} release (current: {current})...");
    }

    let manifest = match fetch_update_target(&base, channel) {
        Ok(m) => m,
        Err(e) => {
            return fail_update(json_out, channel, &current, None, "checking", &e);
        }
    };
    let latest = manifest.version.clone();

    if dry_run {
        let up_to_date = current == latest;
        if json_out {
            println!(
                "{}",
                json!({
                    "channel": channel,
                    "current": current,
                    "latest": latest,
                    "updateAvailable": !up_to_date,
                    "dryRun": true
                })
            );
        } else if up_to_date {
            println!("Already up to date [{channel}]: {current} (dry-run, no changes made)");
        } else {
            println!(
                "Update available [{channel}]: {current} -> {latest} (dry-run, no changes made)"
            );
        }
        return 0;
    }

    if current == latest {
        #[cfg(windows)]
        {
            let _ = cleanup_legacy_ps1_shim(&resolve_install_dir());
        }
        if json_out {
            println!(
                "{}",
                json!({"ok": true, "updated": false, "channel": channel, "current": current, "latest": latest})
            );
        } else {
            println!("Already up to date [{channel}]: {current}");
        }
        return 0;
    }

    if !json_out {
        println!("Channel: {channel} | Target: {current} -> {latest}");
    }

    let install_dir = resolve_install_dir();
    let use_versions_dir = install_dir.join("versions").is_dir();
    let jar_name = format!("stand-assembly-{latest}.jar");
    let jar_dest = if use_versions_dir {
        install_dir.join("versions").join(&latest).join(&jar_name)
    } else {
        install_dir.join(&jar_name)
    };
    let jar_tmp = jar_dest.with_extension("jar.tmp");
    let jar_url = manifest
        .jar_url
        .unwrap_or_else(|| format!("{base}/{jar_name}"));

    let is_tty = std::io::stdout().is_terminal();
    let mut last_milestone: i32 = -1;

    if !json_out && !is_tty {
        println!("[2/6] Downloading {jar_name} ({channel})...");
    }

    if let Err(e) = http_download_file_with_progress(
        &jar_url,
        &jar_tmp,
        manifest.jar_size_bytes,
        |downloaded, total_opt, speed_bps| {
            if json_out {
                return;
            }
            let pct_opt = total_opt
                .filter(|t| *t > 0)
                .map(|t| ((downloaded as f64 * 100.0) / t as f64).min(100.0));
            if is_tty {
                let mut out = std::io::stdout().lock();
                if let Some(pct) = pct_opt {
                    let bar = render_progress_bar(pct, 20);
                    let total = total_opt.unwrap_or(downloaded);
                    let _ = write!(
                        out,
                        "\r\x1b[K[2/6] Downloading {bar} {:5.1}% ({} / {}, {})",
                        pct,
                        format_bytes_human(downloaded),
                        format_bytes_human(total),
                        format_speed_human(speed_bps)
                    );
                } else {
                    let _ = write!(
                        out,
                        "\r\x1b[K[2/6] Downloading {} ({})",
                        format_bytes_human(downloaded),
                        format_speed_human(speed_bps)
                    );
                }
                let _ = out.flush();
            } else if let Some(pct) = pct_opt {
                let milestone = (pct as i32 / 25) * 25;
                if milestone > last_milestone && (milestone == 0 || milestone == 25 || milestone == 50 || milestone == 75 || milestone == 100) {
                    last_milestone = milestone;
                    let total = total_opt.unwrap_or(downloaded);
                    println!(
                        "  [2/6] Downloading {milestone}% ({} / {}, {})",
                        format_bytes_human(downloaded),
                        format_bytes_human(total),
                        format_speed_human(speed_bps)
                    );
                }
            }
        },
    ) {
        if !json_out && is_tty {
            println!();
        }
        let _ = fs::remove_file(&jar_tmp);
        return fail_update(
            json_out,
            channel,
            &current,
            Some(&latest),
            "downloading",
            &format!("Failed to download {jar_url}: {e}"),
        );
    }
    if !json_out && is_tty {
        println!();
    }

    if !json_out {
        println!("[3/6] Verifying artifact integrity...");
    }
    let valid_jar = File::open(&jar_tmp)
        .ok()
        .and_then(|mut f| {
            let mut magic = [0u8; 2];
            f.read_exact(&mut magic).ok()?;
            Some(magic == *b"PK")
        })
        .unwrap_or(false);
    if !valid_jar {
        let _ = fs::remove_file(&jar_tmp);
        return fail_update(
            json_out,
            channel,
            &current,
            Some(&latest),
            "verifying",
            &format!("Downloaded JAR is invalid or corrupt: {jar_url}"),
        );
    }
    if let Some(expected_size) = manifest.jar_size_bytes {
        let actual_size = fs::metadata(&jar_tmp).map(|m| m.len()).unwrap_or(0);
        if actual_size != expected_size {
            let _ = fs::remove_file(&jar_tmp);
            return fail_update(
                json_out,
                channel,
                &current,
                Some(&latest),
                "verifying",
                &format!(
                    "Size mismatch for {jar_url}: got {actual_size} bytes, expected {expected_size}"
                ),
            );
        }
    }

    if !json_out {
        println!("[4/6] Staging binary & JAR...");
    }
    if let Err(e) = fs::rename(&jar_tmp, &jar_dest) {
        let _ = fs::remove_file(&jar_tmp);
        return fail_update(
            json_out,
            channel,
            &current,
            Some(&latest),
            "staging",
            &format!("Failed to install JAR to {}: {e}", jar_dest.display()),
        );
    }

    let mut cli_updated = false;
    if let Some(asset) = platform_cli_asset_name() {
        let exe_new = std::env::current_exe()
            .ok()
            .map(|p| {
                let mut os = p.as_os_str().to_os_string();
                os.push(".new");
                PathBuf::from(os)
            })
            .unwrap_or_else(|| install_dir.join(format!("{asset}.new")));
        let versioned_url = format!("{base}/cli/{latest}/{asset}");
        let latest_url = format!("{base}/{asset}");
        if http_download_file(&versioned_url, &exe_new).is_ok()
            || http_download_file(&latest_url, &exe_new).is_ok()
        {
            match replace_self_binary(&exe_new) {
                Ok(()) => cli_updated = true,
                Err(e) => {
                    let _ = fs::remove_file(&exe_new);
                    if !json_out {
                        eprintln!("warning: native CLI binary update skipped: {e}");
                    }
                }
            }
        } else {
            let _ = fs::remove_file(&exe_new);
        }
    }

    if use_versions_dir {
        let _ = fs::write(install_dir.join("previous-version"), format!("{current}\n"));
    }
    let _ = fs::write(install_dir.join("current-version"), format!("{latest}\n"));

    #[cfg(windows)]
    {
        let _ = cleanup_legacy_ps1_shim(&install_dir);
    }

    if let Some(java_exe) = find_java() {
        if !json_out {
            println!("[5/6] Warming up AppCDS cache...");
        }
        spawn_appcds_warmup(&install_dir, &latest, &jar_dest, &java_exe);
    } else if !json_out {
        println!("[5/6] Skipping AppCDS warmup (java not found)");
    }

    let elapsed_ms = started_at.elapsed().as_millis() as u64;
    if json_out {
        println!(
            "{}",
            json!({
                "ok": true,
                "updated": true,
                "channel": channel,
                "previous": current,
                "version": latest,
                "jar": jar_dest.display().to_string(),
                "cliUpdated": cli_updated,
                "step": "done",
                "elapsedMs": elapsed_ms
            })
        );
    } else {
        println!("[6/6] Done! Updated Stand [{channel}]: {current} -> {latest}");
    }
    0
}

#[cfg(windows)]
fn cleanup_legacy_ps1_shim(install_dir: &Path) -> bool {
    let ps1 = install_dir.join("stand.ps1");
    if ps1.is_file() {
        fs::remove_file(&ps1).is_ok()
    } else {
        false
    }
}

fn config_path_info(data_root: &Path) -> (PathBuf, PathBuf, bool) {
    let write_path = data_root.join("stand.json");
    let read_path = if write_path.is_file() {
        write_path.clone()
    } else {
        let legacy = data_root.join("nebflow.json");
        if legacy.is_file() {
            legacy
        } else {
            write_path.clone()
        }
    };
    let exists = read_path.is_file();
    (read_path, write_path, exists)
}

pub fn cmd_config_path(data_root: &Path, json_out: bool) -> i32 {
    let (read_path, write_path, exists) = config_path_info(data_root);
    if json_out {
        println!(
            "{}",
            json!({
                "path": read_path.display().to_string(),
                "exists": exists,
                "writePath": write_path.display().to_string(),
                "dataRoot": data_root.display().to_string(),
            })
        );
    } else {
        println!("{}", read_path.display());
    }
    0
}

#[derive(Debug, Default, Clone)]
struct SecretSidecar {
    variable_name: Option<String>,
    description: Option<String>,
    tags: Vec<String>,
}

fn read_secrets_sidecar(data_root: &Path) -> std::collections::HashMap<String, SecretSidecar> {
    let mut map = std::collections::HashMap::new();
    let meta_path = data_root.join("secrets-meta.json");
    let Ok(raw) = fs::read_to_string(&meta_path) else {
        return map;
    };
    let Ok(val) = serde_json::from_str::<serde_json::Value>(&raw) else {
        return map;
    };
    let Some(secrets_obj) = val.get("secrets").and_then(|v| v.as_object()) else {
        return map;
    };
    for (name, entry) in secrets_obj {
        let variable_name = entry
            .get("variableName")
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        let description = entry
            .get("description")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string());
        let tags = entry
            .get("tags")
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .filter_map(|v| v.as_str().map(|s| s.trim().to_string()))
                    .filter(|s| !s.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        map.insert(
            name.clone(),
            SecretSidecar {
                variable_name,
                description,
                tags,
            },
        );
    }
    map
}

fn default_secret_var_name(name: &str) -> String {
    name.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() {
                c.to_ascii_uppercase()
            } else {
                '_'
            }
        })
        .collect()
}

fn format_epoch_ms_utc(epoch_ms: u64) -> String {
    if epoch_ms == 0 {
        return String::new();
    }
    let total_secs = (epoch_ms / 1000) as i64;
    let secs_of_day = total_secs.rem_euclid(86_400);
    let days = total_secs.div_euclid(86_400);
    let hour = secs_of_day / 3600;
    let minute = (secs_of_day % 3600) / 60;
    let second = secs_of_day % 60;

    // Howard Hinnant's civil_from_days algorithm (days since 1970-01-01).
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = if m <= 2 { y + 1 } else { y };
    format!("{year:04}-{m:02}-{d:02}T{hour:02}:{minute:02}:{second:02}Z")
}

fn format_secret_mode(meta: &fs::Metadata) -> String {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        format!("{:04o}", meta.permissions().mode() & 0o7777)
    }
    #[cfg(not(unix))]
    {
        let _ = meta;
        "owner-only".to_string()
    }
}

fn build_secret_entry(
    name: &str,
    secrets_dir: &Path,
    meta: Option<&fs::Metadata>,
    sidecar: Option<&SecretSidecar>,
) -> serde_json::Value {
    let variable_name = sidecar
        .and_then(|s| s.variable_name.clone())
        .unwrap_or_else(|| default_secret_var_name(name));
    let description = sidecar
        .and_then(|s| s.description.clone())
        .unwrap_or_default();
    let tags: Vec<String> = sidecar.map(|s| s.tags.clone()).unwrap_or_default();
    let (stored, size, mtime, updated, mode) = match meta {
        Some(m) => {
            let ms = m
                .modified()
                .ok()
                .and_then(|t| t.duration_since(SystemTime::UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0);
            (
                true,
                m.len(),
                ms,
                format_epoch_ms_utc(ms),
                format_secret_mode(m),
            )
        }
        None => (false, 0, 0, String::new(), String::new()),
    };
    let path = secrets_dir.join(name).display().to_string();
    json!({
        "name": name,
        "variableName": variable_name,
        "description": description,
        "tags": tags,
        "size": size,
        "mtime": mtime,
        "updated": updated,
        "mode": mode,
        "refs": [],
        "path": path,
        "stored": stored,
    })
}

fn build_secrets_list(
    data_root: &Path,
    keyword: Option<&str>,
    tags: &[String],
) -> serde_json::Value {
    let secrets_dir = data_root.join("secrets");
    let sidecar_map = read_secrets_sidecar(data_root);

    // IRON RULE: only read_dir + metadata — NEVER open or read secret file contents.
    let mut disk_entries: Vec<(String, fs::Metadata)> = fs::read_dir(&secrets_dir)
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|e| {
            let name = e.file_name().to_string_lossy().to_string();
            if name.starts_with('.') || name.to_ascii_lowercase().contains("rollback") {
                return None;
            }
            let meta = e.metadata().ok()?;
            if !meta.is_file() {
                return None;
            }
            Some((name, meta))
        })
        .collect();
    disk_entries.sort_by(|a, b| a.0.cmp(&b.0));

    let total = disk_entries.len();
    let kw_low = keyword
        .map(|k| k.trim().to_ascii_lowercase())
        .filter(|k| !k.is_empty());

    let mut filtered: Vec<serde_json::Value> = Vec::new();
    for (name, meta) in &disk_entries {
        let sidecar = sidecar_map.get(name);
        let entry = build_secret_entry(name, &secrets_dir, Some(meta), sidecar);

        if let Some(ref kw) = kw_low {
            let var_name = entry
                .get("variableName")
                .and_then(|v| v.as_str())
                .unwrap_or("");
            let desc = entry
                .get("description")
                .and_then(|v| v.as_str())
                .unwrap_or("");
            let entry_tags: Vec<&str> = entry
                .get("tags")
                .and_then(|v| v.as_array())
                .map(|arr| arr.iter().filter_map(|v| v.as_str()).collect())
                .unwrap_or_default();
            let matched = name.to_ascii_lowercase().contains(kw)
                || var_name.to_ascii_lowercase().contains(kw)
                || desc.to_ascii_lowercase().contains(kw)
                || entry_tags
                    .iter()
                    .any(|t| t.to_ascii_lowercase().contains(kw));
            if !matched {
                continue;
            }
        }

        if !tags.is_empty() {
            let entry_tags: Vec<&str> = entry
                .get("tags")
                .and_then(|v| v.as_array())
                .map(|arr| arr.iter().filter_map(|v| v.as_str()).collect())
                .unwrap_or_default();
            let all_tags_match = tags
                .iter()
                .all(|req| entry_tags.iter().any(|t| t.eq_ignore_ascii_case(req)));
            if !all_tags_match {
                continue;
            }
        }

        filtered.push(entry);
    }

    json!({
        "count": filtered.len(),
        "total": total,
        "store": secrets_dir.display().to_string(),
        "query": {
            "keyword": keyword,
            "tags": tags,
        },
        "secrets": filtered,
    })
}

fn build_secret_show(data_root: &Path, name: &str) -> Result<serde_json::Value, String> {
    if name.is_empty() || name.contains('/') || name.contains('\\') || name == "." || name == ".." {
        return Err(format!("Secret '{name}' not found"));
    }
    let secrets_dir = data_root.join("secrets");
    let secret_path = secrets_dir.join(name);
    // IRON RULE: stat only — NEVER open or read the secret file.
    let meta_opt = fs::metadata(&secret_path).ok().filter(|m| m.is_file());
    let sidecar_map = read_secrets_sidecar(data_root);
    let sidecar_opt = sidecar_map.get(name);
    if meta_opt.is_none() && sidecar_opt.is_none() {
        return Err(format!("Secret '{name}' not found"));
    }
    Ok(build_secret_entry(
        name,
        &secrets_dir,
        meta_opt.as_ref(),
        sidecar_opt,
    ))
}

pub fn cmd_secrets(data_root: &Path, args: &[String], json_out: bool) -> i32 {
    let sub = args.first().map(|s| s.as_str()).unwrap_or("usage");
    let rest = if args.is_empty() { &[][..] } else { &args[1..] };
    let secrets_dir = data_root.join("secrets");

    match sub {
        "usage" => {
            let usage_lines = [
                "stand secrets list [--keyword <kw>] [--tag <t1,t2>] [--json]",
                "stand secrets show <name> [--json]",
                "stand secrets show --name <name> [--json]",
                "stand secrets meta <set|delete> ...",
            ];
            let discipline = "values are never displayed by this command (owner-only files)";
            if json_out {
                println!(
                    "{}",
                    json!({
                        "usage": usage_lines,
                        "store": secrets_dir.display().to_string(),
                        "valueDiscipline": discipline,
                    })
                );
            } else {
                println!("Stand secrets — credential metadata store\n");
                println!("Usage:");
                for line in &usage_lines {
                    println!("  {line}");
                }
                println!("\nStore: {}", secrets_dir.display());
                println!("Note: {discipline}");
            }
            0
        }
        "list" => {
            let mut keyword: Option<String> = None;
            let mut tags: Vec<String> = Vec::new();
            let mut i = 0usize;
            while i < rest.len() {
                let a = &rest[i];
                if (a == "--keyword" || a == "-k") && i + 1 < rest.len() {
                    keyword = Some(rest[i + 1].clone());
                    i += 2;
                    continue;
                }
                if let Some(v) = a.strip_prefix("--keyword=").or_else(|| a.strip_prefix("-k=")) {
                    keyword = Some(v.to_string());
                    i += 1;
                    continue;
                }
                if (a == "--tag" || a == "-t") && i + 1 < rest.len() {
                    for part in rest[i + 1].split(',') {
                        let trimmed = part.trim();
                        if !trimmed.is_empty() {
                            tags.push(trimmed.to_string());
                        }
                    }
                    i += 2;
                    continue;
                }
                if let Some(v) = a.strip_prefix("--tag=").or_else(|| a.strip_prefix("-t=")) {
                    for part in v.split(',') {
                        let trimmed = part.trim();
                        if !trimmed.is_empty() {
                            tags.push(trimmed.to_string());
                        }
                    }
                    i += 1;
                    continue;
                }
                i += 1;
            }

            let result = build_secrets_list(data_root, keyword.as_deref(), &tags);
            if json_out {
                println!("{result}");
            } else {
                let items = result
                    .get("secrets")
                    .and_then(|v| v.as_array())
                    .cloned()
                    .unwrap_or_default();
                if items.is_empty() {
                    println!("No secrets found.");
                } else {
                    let rows: Vec<(String, String, String, String, String)> = items
                        .iter()
                        .map(|e| {
                            let name = e
                                .get("name")
                                .and_then(|v| v.as_str())
                                .unwrap_or("")
                                .to_string();
                            let var_name = e
                                .get("variableName")
                                .and_then(|v| v.as_str())
                                .unwrap_or("")
                                .to_string();
                            let updated = e
                                .get("updated")
                                .and_then(|v| v.as_str())
                                .unwrap_or("")
                                .to_string();
                            let tag_str = e
                                .get("tags")
                                .and_then(|v| v.as_array())
                                .map(|arr| {
                                    arr.iter()
                                        .filter_map(|v| v.as_str())
                                        .collect::<Vec<_>>()
                                        .join(",")
                                })
                                .unwrap_or_default();
                            let desc = e
                                .get("description")
                                .and_then(|v| v.as_str())
                                .unwrap_or("")
                                .to_string();
                            (name, var_name, updated, tag_str, desc)
                        })
                        .collect();

                    let w_name = rows.iter().map(|r| r.0.len()).max().unwrap_or(0).max(4);
                    let w_var = rows.iter().map(|r| r.1.len()).max().unwrap_or(0).max(8);
                    let w_upd = rows.iter().map(|r| r.2.len()).max().unwrap_or(0).max(7);
                    let w_tags = rows.iter().map(|r| r.3.len()).max().unwrap_or(0).max(4);

                    println!(
                        "{:<w_name$}  {:<w_var$}  {:<w_upd$}  {:<w_tags$}  DESCRIPTION",
                        "NAME", "VARIABLE", "UPDATED", "TAGS"
                    );
                    for (name, var_name, updated, tag_str, desc) in &rows {
                        println!(
                            "{name:<w_name$}  {var_name:<w_var$}  {updated:<w_upd$}  {tag_str:<w_tags$}  {desc}"
                        );
                    }
                }
            }
            0
        }
        "show" => {
            let mut name_opt: Option<String> = None;
            let mut i = 0usize;
            while i < rest.len() {
                let a = &rest[i];
                if a == "--name" && i + 1 < rest.len() {
                    name_opt = Some(rest[i + 1].clone());
                    i += 2;
                    continue;
                }
                if let Some(v) = a.strip_prefix("--name=") {
                    name_opt = Some(v.to_string());
                    i += 1;
                    continue;
                }
                if !a.starts_with('-') && name_opt.is_none() {
                    name_opt = Some(a.clone());
                }
                i += 1;
            }

            let Some(name) = name_opt.filter(|s| !s.is_empty()) else {
                eprintln!("Missing secret name. Usage: stand secrets show <name>");
                return 1;
            };

            match build_secret_show(data_root, &name) {
                Ok(entry) => {
                    if json_out {
                        println!("{entry}");
                    } else {
                        let e_name = entry.get("name").and_then(|v| v.as_str()).unwrap_or("");
                        let var_name = entry
                            .get("variableName")
                            .and_then(|v| v.as_str())
                            .unwrap_or("");
                        let desc = entry
                            .get("description")
                            .and_then(|v| v.as_str())
                            .unwrap_or("");
                        let tags_str = entry
                            .get("tags")
                            .and_then(|v| v.as_array())
                            .map(|arr| {
                                arr.iter()
                                    .filter_map(|v| v.as_str())
                                    .collect::<Vec<_>>()
                                    .join(", ")
                            })
                            .unwrap_or_default();
                        let stored = entry
                            .get("stored")
                            .and_then(|v| v.as_bool())
                            .unwrap_or(false);
                        let size = entry.get("size").and_then(|v| v.as_u64()).unwrap_or(0);
                        let updated = entry
                            .get("updated")
                            .and_then(|v| v.as_str())
                            .unwrap_or("");
                        let mode = entry.get("mode").and_then(|v| v.as_str()).unwrap_or("");
                        let path = entry.get("path").and_then(|v| v.as_str()).unwrap_or("");

                        println!("Name:        {e_name}");
                        println!("Variable:    {var_name}");
                        println!("Description: {desc}");
                        println!("Tags:        {tags_str}");
                        println!("Stored:      {stored}");
                        println!("Size:        {size} B");
                        println!("Updated:     {updated}");
                        println!("Mode:        {mode}");
                        println!("Path:        {path}");
                        println!("The value is never displayed by this command.");
                    }
                    0
                }
                Err(msg) => {
                    eprintln!("{msg}");
                    1
                }
            }
        }
        other => {
            eprintln!("Unknown secrets subcommand '{other}'. Expected: list, show, usage");
            1
        }
    }
}

pub fn cmd_passthrough(raw_args: &[String]) -> i32 {
    let Some(java_exe) = find_java() else {
        eprintln!("ERROR: no java found - set JAVA_HOME or put a JDK 21+ on PATH");
        return 11;
    };
    let Some(jar_path) = resolve_jar() else {
        eprintln!("ERROR: stand assembly JAR not found");
        return 1;
    };

    let install_dir = resolve_install_dir();
    let version = resolve_version();
    let appcds = find_valid_appcds_archive(&install_dir, &version, &jar_path, &java_exe);

    let mut cmd = Command::new(&java_exe);
    cmd.arg("-Dstdout.encoding=UTF-8")
        .arg("-Dstderr.encoding=UTF-8")
        .arg("--add-opens")
        .arg("java.base/java.lang=ALL-UNNAMED");

    if let Some(jsa) = appcds {
        cmd.arg(format!("-XX:SharedArchiveFile={}", jsa.display()))
            .arg("-cp")
            .arg(&jar_path)
            .arg("nebflow.Main");
    } else {
        cmd.arg("-jar").arg(&jar_path);
    }
    cmd.args(raw_args);

    match cmd.status() {
        Ok(status) => status.code().unwrap_or(1),
        Err(e) => {
            eprintln!("Failed to execute java: {e}");
            1
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn doctor_returns_zero_on_empty_temp_home() {
        let dir = std::env::temp_dir().join(format!("stand-doctor-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let rc = cmd_doctor(&dir, 59991, &["--fix".to_string()], true);
        assert_eq!(rc, 0);
        assert!(dir.join("stand.json").is_file());
        assert!(dir.join("sessions").is_dir());
        assert!(dir.join("logs").is_dir());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn update_rejects_invalid_channel() {
        let rc = cmd_update(
            &["--channel".to_string(), "nightly".to_string()],
            &["update".to_string()],
            false,
        );
        assert_eq!(rc, 1);
    }

    #[test]
    fn config_path_resolves_stand_then_legacy_then_default() {
        let dir =
            std::env::temp_dir().join(format!("stand-cfgpath-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        // Neither exists -> defaults to stand.json, exists = false
        let (read_p, write_p, exists) = config_path_info(&dir);
        assert_eq!(read_p, dir.join("stand.json"));
        assert_eq!(write_p, dir.join("stand.json"));
        assert!(!exists);
        assert_eq!(cmd_config_path(&dir, true), 0);
        assert_eq!(cmd_config_path(&dir, false), 0);

        // Legacy nebflow.json exists -> read_path is nebflow.json, write_path is stand.json
        fs::write(dir.join("nebflow.json"), "{}\n").unwrap();
        let (read_p, write_p, exists) = config_path_info(&dir);
        assert_eq!(read_p, dir.join("nebflow.json"));
        assert_eq!(write_p, dir.join("stand.json"));
        assert!(exists);

        // Both exist -> prefers stand.json
        fs::write(dir.join("stand.json"), "{}\n").unwrap();
        let (read_p, write_p, exists) = config_path_info(&dir);
        assert_eq!(read_p, dir.join("stand.json"));
        assert_eq!(write_p, dir.join("stand.json"));
        assert!(exists);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn secrets_list_and_show_never_expose_secret_values() {
        let dir =
            std::env::temp_dir().join(format!("stand-secrets-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let secrets_dir = dir.join("secrets");
        fs::create_dir_all(&secrets_dir).unwrap();

        let sentinel_a = "SUPER_SECRET_VALUE_DO_NOT_LEAK_12345";
        let sentinel_b = "ANOTHER_SECRET_TOKEN_98765";
        fs::write(secrets_dir.join("aliyun-oss"), sentinel_a).unwrap();
        fs::write(secrets_dir.join("github-pat"), sentinel_b).unwrap();
        // Should be ignored by list
        fs::write(secrets_dir.join(".hidden"), "ignored").unwrap();
        fs::write(secrets_dir.join("aliyun-oss.rollback"), "ignored").unwrap();

        let sidecar = json!({
            "version": 2,
            "secrets": {
                "aliyun-oss": {
                    "variableName": "ALIYUN_OSS_KEY",
                    "description": "Object storage key",
                    "tags": ["cloud", "prod"]
                },
                "ghost-meta": {
                    "variableName": "GHOST_VAR",
                    "description": "Sidecar only",
                    "tags": ["orphan"]
                }
            }
        });
        fs::write(dir.join("secrets-meta.json"), sidecar.to_string()).unwrap();

        // List all
        let list_all = build_secrets_list(&dir, None, &[]);
        let list_all_str = list_all.to_string();
        assert!(!list_all_str.contains(sentinel_a));
        assert!(!list_all_str.contains(sentinel_b));
        assert_eq!(list_all["total"], 2);
        assert_eq!(list_all["count"], 2);
        let items = list_all["secrets"].as_array().unwrap();
        assert_eq!(items[0]["name"], "aliyun-oss");
        assert_eq!(items[0]["variableName"], "ALIYUN_OSS_KEY");
        assert_eq!(items[0]["size"], sentinel_a.len() as u64);
        assert_eq!(items[0]["stored"], true);
        assert_eq!(items[1]["name"], "github-pat");
        assert_eq!(items[1]["variableName"], "GITHUB_PAT");
        assert_eq!(items[1]["size"], sentinel_b.len() as u64);

        // Filter by keyword + tags (AND semantics)
        let filtered = build_secrets_list(
            &dir,
            Some("storage"),
            &["cloud".to_string(), "prod".to_string()],
        );
        assert_eq!(filtered["total"], 2);
        assert_eq!(filtered["count"], 1);
        assert_eq!(filtered["secrets"][0]["name"], "aliyun-oss");

        // Tag mismatch -> 0 results
        let none = build_secrets_list(
            &dir,
            None,
            &["cloud".to_string(), "staging".to_string()],
        );
        assert_eq!(none["total"], 2);
        assert_eq!(none["count"], 0);

        // Show existing file
        let shown = build_secret_show(&dir, "aliyun-oss").unwrap();
        let shown_str = shown.to_string();
        assert!(!shown_str.contains(sentinel_a));
        assert_eq!(shown["name"], "aliyun-oss");
        assert_eq!(shown["variableName"], "ALIYUN_OSS_KEY");
        assert_eq!(shown["stored"], true);
        assert_eq!(shown["size"], sentinel_a.len() as u64);

        // Show sidecar-only entry
        let ghost = build_secret_show(&dir, "ghost-meta").unwrap();
        assert_eq!(ghost["name"], "ghost-meta");
        assert_eq!(ghost["variableName"], "GHOST_VAR");
        assert_eq!(ghost["stored"], false);

        // Show missing entry -> Err
        assert!(build_secret_show(&dir, "does-not-exist").is_err());

        // CLI entrypoints exit codes
        assert_eq!(cmd_secrets(&dir, &[], true), 0);
        assert_eq!(cmd_secrets(&dir, &["list".to_string()], false), 0);
        assert_eq!(
            cmd_secrets(
                &dir,
                &["show".to_string(), "--name".to_string(), "aliyun-oss".to_string()],
                true
            ),
            0
        );
        assert_eq!(
            cmd_secrets(&dir, &["show".to_string(), "missing".to_string()], false),
            1
        );
        assert_eq!(
            cmd_secrets(&dir, &["bogus".to_string()], false),
            1
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn update_channel_resolution_and_progress_formatting() {
        assert_eq!(
            resolve_update_channel(Some("beta"), false, true, "2026.12.01").unwrap(),
            "beta"
        );
        assert_eq!(
            resolve_update_channel(Some("STABLE"), true, false, "2026.12.01-beta.1").unwrap(),
            "stable"
        );
        assert_eq!(
            resolve_update_channel(None, true, false, "2026.12.01").unwrap(),
            "beta"
        );
        assert_eq!(
            resolve_update_channel(None, false, true, "2026.12.01-beta.1").unwrap(),
            "stable"
        );
        assert_eq!(
            resolve_update_channel(None, false, false, "2026.12.01-beta.1").unwrap(),
            "beta"
        );
        assert_eq!(
            resolve_update_channel(None, false, false, "2026.12.01").unwrap(),
            "stable"
        );
        assert!(resolve_update_channel(Some("nightly"), false, false, "2026.12.01").is_err());

        assert_eq!(render_progress_bar(0.0, 10), "[          ]");
        assert_eq!(render_progress_bar(50.0, 10), "[====>     ]");
        assert_eq!(render_progress_bar(100.0, 10), "[==========]");
        assert_eq!(format_bytes_human(512), "512 B");
        assert_eq!(format_bytes_human(2048), "2.0 KB");
        assert_eq!(format_bytes_human(5 * 1024 * 1024), "5.0 MB");
        assert_eq!(format_speed_human(1024 * 1024), "1.0 MB/s");
    }

    #[cfg(windows)]
    #[test]
    fn cleanup_legacy_ps1_shim_removes_only_stand_ps1() {
        let dir = std::env::temp_dir().join(format!(
            "stand-cli-ps1-cleanup-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let ps1 = dir.join("stand.ps1");
        let cmd = dir.join("stand.cmd");
        let sh = dir.join("stand");
        fs::write(&ps1, "legacy").unwrap();
        fs::write(&cmd, "@echo off\r\n").unwrap();
        fs::write(&sh, "#!/usr/bin/env sh\n").unwrap();

        assert!(cleanup_legacy_ps1_shim(&dir));
        assert!(!ps1.exists(), "stand.ps1 must be removed");
        assert!(cmd.exists(), "stand.cmd must remain");
        assert!(sh.exists(), "stand bash shim must remain");
        assert!(!cleanup_legacy_ps1_shim(&dir), "second call is a no-op");

        let _ = fs::remove_dir_all(&dir);
    }
}
