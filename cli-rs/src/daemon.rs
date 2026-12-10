use std::fs::{self, OpenOptions};
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use serde_json::json;

use crate::http::{check_health, get_json, tcp_connect_accepted};
use crate::paths::{
    find_appcds_archive, find_java, pid_file_path, pid_meta_path, read_auth_token,
    resolve_install_dir, resolve_jar, resolve_version,
};
use crate::proc::{is_pid_running, stop_pid};

const DAEMON_OUT_MAX_BYTES: u64 = 16 * 1024 * 1024;
const READY_POLL_MS: u64 = 50;
const DEFAULT_READY_TIMEOUT_SEC: u64 = 120;

pub fn read_pid(data_root: &Path) -> Option<u32> {
    let p = pid_file_path(data_root);
    let raw = fs::read_to_string(p).ok()?;
    raw.trim().parse::<u32>().ok().filter(|&id| id > 0)
}

pub fn remove_pid_files(data_root: &Path) {
    let _ = fs::remove_file(pid_file_path(data_root));
    let _ = fs::remove_file(pid_meta_path(data_root));
}

pub fn write_provisional_meta(data_root: &Path, pid: u32) {
    let meta = json!({
        "startedBy": "launcher",
        "mode": "daemon",
        "pid": pid
    });
    let _ = fs::write(pid_meta_path(data_root), meta.to_string());
}

pub fn read_apply_state(data_root: &Path) -> Option<serde_json::Value> {
    let raw = fs::read_to_string(data_root.join("apply").join("state.json")).ok()?;
    serde_json::from_str(&raw).ok()
}

pub fn format_apply_failure_notice(data_root: &Path, state: &serde_json::Value) -> Option<String> {
    let phase = state.get("phase").and_then(|v| v.as_str())?;
    if !matches!(phase, "failed" | "rolled-back" | "interrupted") {
        return None;
    }
    let kind = state.get("kind").and_then(|v| v.as_str()).unwrap_or("apply");
    let cause = state
        .get("cause")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("unknown error");
    let ts = state
        .get("ts")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .map(|t| format!(" at {t}"))
        .unwrap_or_default();
    let log = data_root.join("logs").join("apply-restart.log");
    Some(format!(
        "WARN: last {kind} apply {phase}{ts}: {cause}\n      recovery: inspect {} and re-run 'stand restart' (or 'stand stop --force && stand start')",
        log.display()
    ))
}

pub fn read_pid_meta(data_root: &Path) -> Option<serde_json::Value> {
    let raw = fs::read_to_string(pid_meta_path(data_root)).ok()?;
    serde_json::from_str(&raw).ok()
}

/// Preserve the root exception/error line when Cats Effect fiber traces push
/// it above the last `tail_limit` lines of `daemon.out`.
pub fn summarize_failure_lines(lines: &[String], tail_limit: usize) -> Vec<String> {
    if lines.len() <= tail_limit {
        return lines.to_vec();
    }
    let split_at = lines.len() - tail_limit;
    let head = &lines[..split_at];
    let tail = &lines[split_at..];

    let root_err = head.iter().rev().find(|l| {
        let trimmed = l.trim();
        !trimmed.is_empty()
            && !l.starts_with(' ')
            && !l.starts_with('\t')
            && (trimmed.contains("Exception")
                || trimmed.contains("Error")
                || trimmed.contains("ERROR")
                || trimmed.contains("FATAL"))
    });

    match root_err {
        Some(err) => {
            let mut out = Vec::with_capacity(tail.len() + 2);
            out.push(err.clone());
            out.push("...".to_string());
            out.extend_from_slice(tail);
            out
        }
        None => tail.to_vec(),
    }
}

fn tail_daemon_out(daemon_out: &Path, limit: usize) -> Vec<String> {
    let Ok(content) = fs::read_to_string(daemon_out) else {
        return Vec::new();
    };
    let lines: Vec<String> = content.lines().map(|l| l.to_string()).collect();
    summarize_failure_lines(&lines, limit)
}

fn ready_timeout() -> Duration {
    for var in ["STAND_DAEMON_READY_TIMEOUT_SEC", "NEBFLOW_DAEMON_READY_TIMEOUT_SEC"] {
        if let Ok(raw) = std::env::var(var) {
            if let Ok(sec) = raw.trim().parse::<u64>() {
                if sec > 0 {
                    return Duration::from_secs(sec);
                }
            }
        }
    }
    Duration::from_secs(DEFAULT_READY_TIMEOUT_SEC)
}

pub fn cmd_status(data_root: &Path, port: u16, json_out: bool) -> i32 {
    let pid_opt = read_pid(data_root);
    let pid_running = pid_opt.is_some_and(is_pid_running);
    let token = read_auth_token(data_root);
    let probe_timeout = Duration::from_millis(80);
    let (health, tcp_accepted) = match get_json(port, "/api/health", token.as_deref(), probe_timeout)
    {
        Ok((200, val)) => match crate::http::parse_health_json(val) {
            Ok(h) if h.is_ok() => (Some(h), true),
            _ => (None, true),
        },
        Ok(_) => (None, true),
        Err(e) if !e.starts_with("connect ") => (None, true),
        Err(_) => (None, false),
    };

    let running = pid_running || health.is_some();
    let foreign = !running && tcp_accepted;

    let meta = read_pid_meta(data_root);
    let started_by = meta
        .as_ref()
        .and_then(|m| m.get("startedBy"))
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());
    let mode = meta
        .as_ref()
        .and_then(|m| m.get("mode"))
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());
    let daemon = started_by.as_deref().map(|s| s == "launcher");
    let apply_state = read_apply_state(data_root);
    let apply_failure = apply_state
        .as_ref()
        .and_then(|s| format_apply_failure_notice(data_root, s));

    let code = if running {
        0
    } else if foreign {
        4
    } else {
        3
    };

    if json_out {
        let obj = json!({
            "running": running,
            "pid": if pid_running { pid_opt } else { None },
            "port": port,
            "foreign": foreign,
            "phase": health.as_ref().and_then(|h| h.phase.as_deref()),
            "version": health.as_ref().and_then(|h| h.version.as_deref()),
            "startedBy": started_by,
            "mode": mode,
            "daemon": daemon,
            "lastApply": apply_state,
        });
        println!("{obj}");
    } else if running {
        let pid_str = if pid_running {
            format!("pid {}", pid_opt.unwrap())
        } else {
            "no pid file".to_string()
        };
        let phase_str = health
            .as_ref()
            .and_then(|h| h.phase.as_deref())
            .map(|p| format!(" [{p}]"))
            .unwrap_or_default();
        println!("Stand is running ({pid_str}, port {port}){phase_str}");
        if let Some(msg) = &apply_failure {
            println!("{msg}");
        }
    } else if foreign {
        println!("Port {port} is occupied by another process");
        if let Some(msg) = &apply_failure {
            println!("{msg}");
        }
    } else {
        println!("Stand is not running");
        if let Some(msg) = &apply_failure {
            println!("{msg}");
        }
    }
    code
}

pub fn cmd_health(data_root: &Path, port: u16, json_out: bool) -> i32 {
    let pid_opt = read_pid(data_root);
    let pid_running = pid_opt.is_some_and(is_pid_running);
    let token = read_auth_token(data_root);
    let health_res = get_json(port, "/api/health", token.as_deref(), Duration::from_millis(400));

    let cli_version = resolve_version();
    let java_ok = find_java().is_some();
    let home_exists = data_root.exists();
    let home_writable = home_exists
        && fs::metadata(data_root)
            .map(|m| !m.permissions().readonly())
            .unwrap_or(false);

    let (api_reachable, parsed_opt) = match health_res {
        Ok((200, val)) => match crate::http::parse_health_json(val) {
            Ok(h) => (true, Some(h)),
            Err(_) => (false, None),
        },
        _ => (false, None),
    };

    let providers_down = parsed_opt
        .as_ref()
        .map(|h| {
            h.providers
                .values()
                .filter(|s| s.trim() != "up")
                .count()
        })
        .unwrap_or(0);
    let search_status = parsed_opt
        .as_ref()
        .map(|h| h.search_status.as_str())
        .unwrap_or("unreadable");

    let status = if !api_reachable {
        "down"
    } else if !java_ok || !home_writable || providers_down > 0 || search_status == "down" {
        "degraded"
    } else {
        "ok"
    };

    let exit_code = match status {
        "ok" => 0,
        "degraded" => 1,
        _ => 2,
    };

    if json_out {
        let obj = json!({
            "status": status,
            "cliVersion": cli_version,
            "port": port,
            "pid": if pid_running { pid_opt } else { None },
            "apiReachable": api_reachable,
            "javaOk": java_ok,
            "homeWritable": home_writable,
            "gateway": parsed_opt.as_ref().map(|h| &h.raw),
        });
        println!("{obj}");
    } else {
        println!("status: {status}");
        println!(
            "self: cli {cli_version} · java {} · home {}",
            if java_ok { "ok" } else { "missing" },
            if home_writable { "writable" } else { "not writable" }
        );
        if let Some(h) = &parsed_opt {
            let who = if pid_running {
                format!("pid {}", pid_opt.unwrap())
            } else {
                "no pid file".to_string()
            };
            let ver = h
                .version
                .as_deref()
                .map(|v| format!(" · api {v}"))
                .unwrap_or_default();
            let phase = h
                .phase
                .as_deref()
                .map(|p| format!(" · phase {p}"))
                .unwrap_or_default();
            println!("gateway: reachable ({who}, port {port}){ver}{phase}");
            println!(
                "dependencies: providers down={providers_down} · search={search_status}"
            );
        } else if pid_running {
            println!(
                "gateway: pid file says running (pid {}, port {port}) but API is unreachable",
                pid_opt.unwrap()
            );
        } else {
            println!("gateway: not running (port {port})");
        }
    }

    exit_code
}

pub fn cmd_stop(data_root: &Path, port: u16, _force: bool, tree: bool, json_out: bool) -> i32 {
    let Some(pid) = read_pid(data_root) else {
        if json_out {
            println!("{}", json!({"stopped": false, "reason": "not_running"}));
        } else {
            println!("Stand is not running");
        }
        return 3;
    };

    if !is_pid_running(pid) {
        remove_pid_files(data_root);
        if json_out {
            println!("{}", json!({"stopped": false, "reason": "not_running"}));
        } else {
            println!("Stand is not running");
        }
        return 3;
    }

    if let Err(e) = stop_pid(pid, tree, Duration::from_secs(3)) {
        if json_out {
            eprintln!("{}", json!({"stopped": false, "pid": pid, "error": e}));
        } else {
            eprintln!("Failed to stop Stand (pid {pid}): {e}");
        }
        return 1;
    }

    // Wait briefly for TCP port to close so immediate `start` after `stop` won't collide.
    let port_deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < port_deadline {
        if !tcp_connect_accepted(port, Duration::from_millis(30)) {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }

    remove_pid_files(data_root);
    if json_out {
        println!("{}", json!({"stopped": true, "pid": pid}));
    } else {
        println!("Stand stopped (pid {pid})");
    }
    0
}

pub fn cmd_start(data_root: &Path, port: u16, no_browser: bool, json_out: bool) -> i32 {
    if let Some(pid) = read_pid(data_root) {
        if is_pid_running(pid) {
            if json_out {
                println!(
                    "{}",
                    json!({"started": true, "alreadyRunning": true, "pid": pid, "port": port})
                );
            } else {
                println!("Stand is already running (pid {pid}) — http://localhost:{port}");
            }
            return 0;
        }
    }

    let token = read_auth_token(data_root);
    if check_health(port, token.as_deref(), Duration::from_millis(150)).is_some() {
        if json_out {
            println!(
                "{}",
                json!({"started": true, "alreadyRunning": true, "port": port})
            );
        } else {
            println!("Stand is already running (port {port}) — http://localhost:{port}");
        }
        return 0;
    }

    if tcp_connect_accepted(port, Duration::from_millis(100)) {
        eprintln!("Port {port} is already occupied by another process");
        return 1;
    }

    let Some(java_exe) = find_java() else {
        eprintln!("ERROR: no java found - set JAVA_HOME or put a JDK 21+ on PATH");
        return 11;
    };
    let Some(jar_path) = resolve_jar() else {
        eprintln!("ERROR: stand assembly JAR not found");
        return 1;
    };

    let logs_dir = data_root.join("logs");
    if let Err(e) = fs::create_dir_all(&logs_dir) {
        eprintln!("Failed to create logs dir {}: {e}", logs_dir.display());
        return 1;
    }
    let daemon_out = logs_dir.join("daemon.out");
    if let Ok(meta) = fs::metadata(&daemon_out) {
        if meta.len() > DAEMON_OUT_MAX_BYTES {
            let _ = fs::rename(&daemon_out, logs_dir.join("daemon.out.old"));
        }
    }

    let out_file = match OpenOptions::new()
        .create(true)
        .append(true)
        .open(&daemon_out)
    {
        Ok(f) => f,
        Err(e) => {
            eprintln!("Failed to open {}: {e}", daemon_out.display());
            return 1;
        }
    };
    let err_file = match out_file.try_clone() {
        Ok(f) => f,
        Err(e) => {
            eprintln!("Failed to clone output handle: {e}");
            return 1;
        }
    };

    let install_dir = resolve_install_dir();
    let version = resolve_version();
    let appcds = find_appcds_archive(&install_dir, &version);

    let mut cmd = Command::new(&java_exe);
    cmd.arg("-Dstdout.encoding=UTF-8")
        .arg("-Dstderr.encoding=UTF-8")
        .arg("--add-opens")
        .arg("java.base/java.lang=ALL-UNNAMED");

    if let Some(jsa) = &appcds {
        cmd.arg(format!("-XX:SharedArchiveFile={}", jsa.display()));
    }

    cmd.arg("-cp")
        .arg(&jar_path)
        .arg("nebflow.Main")
        .arg("--home")
        .arg(data_root)
        .arg("--port")
        .arg(port.to_string())
        .arg("--daemon-child");

    if no_browser {
        cmd.arg("--no-browser");
    }

    cmd.stdin(Stdio::null())
        .stdout(Stdio::from(out_file))
        .stderr(Stdio::from(err_file));

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
        const DETACHED_PROCESS: u32 = 0x0000_0008;
        cmd.creation_flags(CREATE_NEW_PROCESS_GROUP | DETACHED_PROCESS);
    }

    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        unsafe {
            cmd.pre_exec(|| {
                if libc::setsid() == -1 {
                    return Err(std::io::Error::last_os_error());
                }
                Ok(())
            });
        }
    }

    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => {
            eprintln!("Failed to spawn java daemon: {e}");
            return 1;
        }
    };

    let child_pid = child.id();
    write_provisional_meta(data_root, child_pid);

    let timeout = ready_timeout();
    let deadline = Instant::now() + timeout;
    loop {
        if let Ok(Some(_status)) = child.try_wait() {
            let tail = tail_daemon_out(&daemon_out, 20);
            eprintln!("daemon child exited before becoming ready — last lines of daemon.out:");
            for line in &tail {
                eprintln!("{line}");
            }
            eprintln!("(full log: {})", daemon_out.display());
            return 1;
        }

        if let Some(h) = check_health(port, token.as_deref(), Duration::from_millis(120)) {
            let url = format!("http://localhost:{port}");
            if json_out {
                println!(
                    "{}",
                    json!({
                        "started": true,
                        "pid": child_pid,
                        "port": port,
                        "url": url,
                        "phase": h.phase,
                        "appcds": appcds.is_some(),
                    })
                );
            } else {
                println!("Stand started (pid {child_pid}) — {url}");
            }
            return 0;
        }

        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            let tail = tail_daemon_out(&daemon_out, 20);
            eprintln!(
                "daemon child did not become ready in time — destroyed (pid {child_pid}); last lines of daemon.out:"
            );
            for line in &tail {
                eprintln!("{line}");
            }
            eprintln!("(full log: {})", daemon_out.display());
            return 1;
        }

        std::thread::sleep(Duration::from_millis(READY_POLL_MS));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn summarize_preserves_root_exception_above_tail() {
        let mut lines = vec![
            "starting...".to_string(),
            "java.lang.IllegalStateException: bind failed".to_string(),
        ];
        for i in 0..25 {
            lines.push(format!("    at cats.effect.Fiber.run({i})"));
        }
        let out = summarize_failure_lines(&lines, 20);
        assert_eq!(out[0], "java.lang.IllegalStateException: bind failed");
        assert_eq!(out[1], "...");
        assert_eq!(out.len(), 22);
    }

    #[test]
    fn format_apply_failure_notice_exposes_failed_cause_and_ignores_done() {
        let root = std::env::temp_dir().join("stand-daemon-test");
        let failed = json!({
            "kind": "restart",
            "phase": "failed",
            "port": 6138,
            "cause": "stop leg rc=1: instance ownership is unknown",
            "ts": "2026-12-10 10:49:00"
        });
        let msg = format_apply_failure_notice(&root, &failed).unwrap();
        assert!(msg.contains("stop leg rc=1: instance ownership is unknown"));
        assert!(msg.contains("recovery:"));

        let done = json!({"kind": "restart", "phase": "done", "port": 6138});
        assert!(format_apply_failure_notice(&root, &done).is_none());
    }
}
