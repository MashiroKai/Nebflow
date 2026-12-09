use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::{Duration, SystemTime};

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
         \n\
         Other commands (recall, secrets, config, chat, etc.)\n\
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

fn http_download_file(url: &str, dest: &Path) -> Result<(), String> {
    if let Some(parent) = dest.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Some(curl) = find_in_path(if cfg!(windows) { "curl.exe" } else { "curl" }) {
        let out = Command::new(curl)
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
            .output()
            .map_err(|e| format!("curl failed: {e}"))?;
        if out.status.success() {
            return Ok(());
        }
    }
    #[cfg(windows)]
    {
        let ps_cmd = format!(
            "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; Invoke-WebRequest -UseBasicParsing -Uri '{}' -OutFile '{}' -TimeoutSec 300",
            url.replace('\'', "''"),
            dest.to_string_lossy().replace('\'', "''")
        );
        let out = Command::new("powershell")
            .args(["-NoProfile", "-NonInteractive", "-Command", &ps_cmd])
            .output()
            .map_err(|e| format!("powershell failed: {e}"))?;
        if out.status.success() {
            return Ok(());
        }
        Err(String::from_utf8_lossy(&out.stderr).trim().to_string())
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

pub fn cmd_update(args: &[String], raw_args: &[String], json_out: bool) -> i32 {
    cleanup_old_self_binary();

    let mut beta = false;
    let mut channel_arg: Option<String> = None;
    let mut dry_run = false;
    let mut i = 0usize;
    while i < args.len() {
        match args[i].as_str() {
            "-b" | "--beta" => beta = true,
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
    let channel = if let Some(ch) = channel_arg {
        match ch.to_ascii_lowercase().as_str() {
            "stable" => "stable",
            "beta" => "beta",
            other => {
                eprintln!("Invalid --channel '{other}': expected 'stable' or 'beta'");
                return 1;
            }
        }
    } else if beta || current.contains("-beta.") {
        "beta"
    } else {
        "stable"
    };

    let base = release_base_url();
    let pointer_url = if channel == "beta" {
        format!("{base}/latest-beta-version.txt")
    } else {
        format!("{base}/latest-version.txt")
    };

    let latest_raw = match http_fetch_text(&pointer_url) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("Failed to check {channel} version from {pointer_url}: {e}");
            return 1;
        }
    };
    let latest = normalize_version(&latest_raw);
    if latest.is_empty() {
        eprintln!("Empty version pointer returned from {pointer_url}");
        return 1;
    }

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
            println!("Update available [{channel}]: {current} -> {latest} (dry-run, no changes made)");
        }
        return 0;
    }

    if current == latest {
        if json_out {
            println!(
                "{}",
                json!({"updated": false, "channel": channel, "current": current, "latest": latest})
            );
        } else {
            println!("Already up to date [{channel}]: {current}");
        }
        return 0;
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
    let jar_url = format!("{base}/{jar_name}");

    if !json_out {
        println!("Downloading Stand {latest} ({channel})...");
    }
    if let Err(e) = http_download_file(&jar_url, &jar_tmp) {
        let _ = fs::remove_file(&jar_tmp);
        eprintln!("Failed to download {jar_url}: {e}");
        return 1;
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
        eprintln!("Downloaded JAR is invalid or corrupt: {jar_url}");
        return 1;
    }
    if let Err(e) = fs::rename(&jar_tmp, &jar_dest) {
        let _ = fs::remove_file(&jar_tmp);
        eprintln!("Failed to install JAR to {}: {e}", jar_dest.display());
        return 1;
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
                    eprintln!("warning: native CLI binary update skipped: {e}");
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

    if let Some(java_exe) = find_java() {
        spawn_appcds_warmup(&install_dir, &latest, &jar_dest, &java_exe);
    }

    if json_out {
        println!(
            "{}",
            json!({
                "updated": true,
                "channel": channel,
                "previous": current,
                "version": latest,
                "jar": jar_dest.display().to_string(),
                "cliUpdated": cli_updated
            })
        );
    } else {
        println!("Updated Stand [{channel}]: {current} -> {latest}");
    }
    0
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
}
