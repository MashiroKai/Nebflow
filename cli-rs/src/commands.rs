use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::{Duration, SystemTime};

use serde_json::json;

use crate::paths::{find_java, resolve_jar};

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
           status             Check if Gateway is running\n\
           health             Show health readings (self / gateway / dependencies)\n\
           logs               Locate and read log files (path | list | tail)\n\
         \n\
         Other commands (recall, doctor, secrets, config, chat, update, etc.)\n\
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
            entries.sort_by(|a, b| b.0.cmp(&a.0));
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

pub fn cmd_passthrough(raw_args: &[String]) -> i32 {
    let Some(java_exe) = find_java() else {
        eprintln!("ERROR: no java found - set JAVA_HOME or put a JDK 21+ on PATH");
        return 11;
    };
    let Some(jar_path) = resolve_jar() else {
        eprintln!("ERROR: stand assembly JAR not found");
        return 1;
    };

    let mut cmd = Command::new(&java_exe);
    cmd.arg("-Dstdout.encoding=UTF-8")
        .arg("-Dstderr.encoding=UTF-8")
        .arg("--add-opens")
        .arg("java.base/java.lang=ALL-UNNAMED")
        .arg("-jar")
        .arg(&jar_path)
        .args(raw_args);

    match cmd.status() {
        Ok(status) => status.code().unwrap_or(1),
        Err(e) => {
            eprintln!("Failed to execute java: {e}");
            1
        }
    }
}
