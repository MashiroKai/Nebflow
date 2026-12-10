use std::path::{Path, PathBuf};

use crate::version::{
    extract_version_from_jar_name, normalize_version, read_current_version_file, winsort_key,
};

pub const DEFAULT_PORT: u16 = 6138;

#[derive(Debug, Clone)]
pub struct ResolvedHome {
    pub path: PathBuf,
    pub overridden: bool,
}

pub fn user_home_dir() -> PathBuf {
    #[cfg(windows)]
    {
        if let Ok(p) = std::env::var("USERPROFILE") {
            if !p.trim().is_empty() {
                return PathBuf::from(p);
            }
        }
        if let (Ok(d), Ok(p)) = (std::env::var("HOMEDRIVE"), std::env::var("HOMEPATH")) {
            return PathBuf::from(format!("{d}{p}"));
        }
    }
    if let Ok(h) = std::env::var("HOME") {
        if !h.trim().is_empty() {
            return PathBuf::from(h);
        }
    }
    PathBuf::from(".")
}

pub fn expand_tilde(raw: &str) -> PathBuf {
    let trimmed = raw.trim();
    if trimmed == "~" {
        return user_home_dir();
    }
    if let Some(rest) = trimmed.strip_prefix("~/").or_else(|| trimmed.strip_prefix("~\\")) {
        return user_home_dir().join(rest);
    }
    PathBuf::from(trimmed)
}

pub fn resolve_data_root(cli_home: Option<&str>) -> ResolvedHome {
    if let Some(h) = cli_home {
        if !h.trim().is_empty() {
            return ResolvedHome {
                path: expand_tilde(h),
                overridden: true,
            };
        }
    }
    for var in [
        "STAND_HOME",
        "STAND_DATA_DIR",
        "NEBFLOW_HOME",
        "NEBFLOW_DATA_DIR",
    ] {
        if let Ok(v) = std::env::var(var) {
            if !v.trim().is_empty() {
                return ResolvedHome {
                    path: expand_tilde(&v),
                    overridden: true,
                };
            }
        }
    }
    let home = user_home_dir();
    let stand = home.join(".stand");
    let nebflow = home.join(".nebflow");
    let chosen = if !stand.exists() && nebflow.exists() {
        nebflow
    } else {
        stand
    };
    ResolvedHome {
        path: chosen,
        overridden: false,
    }
}

pub fn default_install_dir() -> PathBuf {
    #[cfg(windows)]
    {
        if let Ok(local) = std::env::var("LOCALAPPDATA") {
            if !local.trim().is_empty() {
                return PathBuf::from(local).join("stand");
            }
        }
        user_home_dir().join("AppData").join("Local").join("stand")
    }
    #[cfg(not(windows))]
    {
        user_home_dir().join(".stand")
    }
}

fn dir_has_stand_artifacts(dir: &Path) -> bool {
    if dir.join("current-version").is_file() {
        return true;
    }
    if let Ok(entries) = std::fs::read_dir(dir) {
        for entry in entries.flatten() {
            if let Some(name) = entry.file_name().to_str() {
                if (name.starts_with("stand-assembly-") || name.starts_with("nebflow-assembly-"))
                    && name.ends_with(".jar")
                {
                    return true;
                }
            }
        }
    }
    false
}

pub fn resolve_install_dir() -> PathBuf {
    if let Ok(dir) = std::env::var("STAND_INSTALL_DIR") {
        if !dir.trim().is_empty() {
            return expand_tilde(&dir);
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(parent) = exe.parent() {
            if dir_has_stand_artifacts(parent) {
                return parent.to_path_buf();
            }
        }
    }
    default_install_dir()
}

pub fn resolve_jar_in_dir(install_dir: &Path, stand_jar_env: Option<&str>) -> Option<PathBuf> {
    if let Some(env_jar) = stand_jar_env {
        let p = PathBuf::from(env_jar.trim());
        if p.is_file() {
            return Some(p);
        }
    }

    if let Some(ver) = read_current_version_file(install_dir) {
        let ver_dir = install_dir.join("versions").join(&ver);
        let exact = ver_dir.join(format!("stand-assembly-{ver}.jar"));
        if exact.is_file() {
            return Some(exact);
        }
        if let Ok(entries) = std::fs::read_dir(&ver_dir) {
            for entry in entries.flatten() {
                let p = entry.path();
                if p.is_file() && p.extension().and_then(|e| e.to_str()) == Some("jar") {
                    return Some(p);
                }
            }
        }
        let flat = install_dir.join(format!("stand-assembly-{ver}.jar"));
        if flat.is_file() {
            return Some(flat);
        }
        let flat_nf = install_dir.join(format!("nebflow-assembly-{ver}.jar"));
        if flat_nf.is_file() {
            return Some(flat_nf);
        }
    }

    let mut best: Option<(String, PathBuf)> = None;
    if let Ok(entries) = std::fs::read_dir(install_dir) {
        for entry in entries.flatten() {
            let p = entry.path();
            if !p.is_file() {
                continue;
            }
            let Some(name) = p.file_name().and_then(|n| n.to_str()) else {
                continue;
            };
            if !(name.starts_with("stand-assembly-") || name.starts_with("nebflow-assembly-"))
                || !name.ends_with(".jar")
            {
                continue;
            }
            if let Some(ver) = extract_version_from_jar_name(name) {
                if let Some(key) = winsort_key(&ver) {
                    let replace = match &best {
                        None => true,
                        Some((best_key, _)) => key > *best_key,
                    };
                    if replace {
                        best = Some((key, p));
                    }
                }
            }
        }
    }
    best.map(|(_, p)| p)
}

pub fn resolve_jar() -> Option<PathBuf> {
    let install_dir = resolve_install_dir();
    let env_jar = std::env::var("STAND_JAR").ok();
    resolve_jar_in_dir(&install_dir, env_jar.as_deref())
}

pub fn resolve_version_in_dir(install_dir: &Path, stand_jar_env: Option<&str>) -> String {
    if let Some(ver) = read_current_version_file(install_dir) {
        return ver;
    }
    if let Some(jar) = resolve_jar_in_dir(install_dir, stand_jar_env) {
        if let Some(name) = jar.file_name().and_then(|n| n.to_str()) {
            if let Some(ver) = extract_version_from_jar_name(name) {
                return ver;
            }
        }
    }
    normalize_version(env!("CARGO_PKG_VERSION"))
}

pub fn resolve_version() -> String {
    let install_dir = resolve_install_dir();
    let env_jar = std::env::var("STAND_JAR").ok();
    resolve_version_in_dir(&install_dir, env_jar.as_deref())
}

pub fn read_config_port(data_root: &Path) -> Option<u16> {
    for fname in ["stand.json", "nebflow.json"] {
        let p = data_root.join(fname);
        if let Ok(content) = std::fs::read_to_string(&p) {
            if let Ok(v) = serde_json::from_str::<serde_json::Value>(&content) {
                if let Some(port) = v.get("port").and_then(|x| x.as_u64()) {
                    if (1..=65535).contains(&port) {
                        return Some(port as u16);
                    }
                }
            }
        }
    }
    None
}

pub fn resolve_port(
    cli_port: Option<u16>,
    data_root: &Path,
    overridden: bool,
    env_port: Option<u16>,
) -> Result<u16, String> {
    if let Some(p) = cli_port {
        return Ok(p);
    }
    if !overridden {
        if let Some(p) = env_port {
            return Ok(p);
        }
    }
    if let Some(p) = read_config_port(data_root) {
        return Ok(p);
    }
    if !overridden {
        return Ok(DEFAULT_PORT);
    }
    Err(format!(
        "isolated home ({}) has no 'port' in stand.json and no --port was specified (refusing silent fallback to {DEFAULT_PORT})",
        data_root.display()
    ))
}

pub fn env_gateway_port() -> Option<u16> {
    for var in ["STAND_GATEWAY_PORT", "NEBFLOW_GATEWAY_PORT"] {
        if let Ok(raw) = std::env::var(var) {
            if let Ok(p) = raw.trim().parse::<u16>() {
                if p > 0 {
                    return Some(p);
                }
            }
        }
    }
    None
}

pub fn read_auth_token(data_root: &Path) -> Option<String> {
    let p = data_root.join("auth.json");
    let raw = std::fs::read_to_string(p).ok()?;
    serde_json::from_str::<String>(raw.trim()).ok()
}

pub fn pid_file_path(data_root: &Path) -> PathBuf {
    data_root.join(".pid")
}

pub fn pid_meta_path(data_root: &Path) -> PathBuf {
    data_root.join(".pid.meta")
}

pub fn appcds_disabled() -> bool {
    if let Ok(v) = std::env::var("STAND_APPCDS") {
        let lower = v.trim().to_ascii_lowercase();
        return matches!(lower.as_str(), "0" | "false" | "off" | "no");
    }
    false
}

pub fn appcds_archive_path(install_dir: &Path, version: &str) -> PathBuf {
    let ver_dir = install_dir.join("versions").join(version);
    if ver_dir.is_dir() {
        ver_dir.join("stand.jsa")
    } else {
        install_dir.join("stand.jsa")
    }
}

pub fn appcds_meta_path(jsa_path: &Path) -> PathBuf {
    let mut os = jsa_path.as_os_str().to_os_string();
    os.push(".meta");
    PathBuf::from(os)
}

pub fn write_appcds_meta(
    jsa_path: &Path,
    version: &str,
    jar_path: &Path,
    java_path: &Path,
) -> std::io::Result<()> {
    let jar_size = std::fs::metadata(jar_path).map(|m| m.len()).unwrap_or(0);
    let meta = serde_json::json!({
        "version": version,
        "jarSize": jar_size,
        "java": java_path.to_string_lossy(),
    });
    std::fs::write(appcds_meta_path(jsa_path), meta.to_string())
}

pub fn invalidate_appcds_archive(jsa_path: &Path) {
    let _ = std::fs::remove_file(jsa_path);
    let _ = std::fs::remove_file(appcds_meta_path(jsa_path));
}

pub fn find_valid_appcds_archive(
    install_dir: &Path,
    version: &str,
    jar_path: &Path,
    java_path: &Path,
) -> Option<PathBuf> {
    if appcds_disabled() {
        return None;
    }
    let jar_size = std::fs::metadata(jar_path).ok()?.len();
    let java_str = java_path.to_string_lossy();
    let candidates = [
        (install_dir.join("versions").join(version).join("stand.jsa"), true),
        (install_dir.join(format!("stand-{version}.jsa")), true),
        (install_dir.join("stand.jsa"), false),
    ];
    for (p, version_in_path) in candidates {
        let Ok(meta_file) = std::fs::metadata(&p) else {
            continue;
        };
        if !meta_file.is_file() || meta_file.len() == 0 {
            continue;
        }
        let meta_p = appcds_meta_path(&p);
        if let Ok(raw) = std::fs::read_to_string(&meta_p) {
            if let Ok(val) = serde_json::from_str::<serde_json::Value>(&raw) {
                let ver_ok = val.get("version").and_then(|v| v.as_str()) == Some(version);
                let size_ok = val.get("jarSize").and_then(|v| v.as_u64()) == Some(jar_size);
                let java_ok = val
                    .get("java")
                    .and_then(|v| v.as_str())
                    .map(|j| j == java_str.as_ref())
                    .unwrap_or(true);
                if ver_ok && size_ok && java_ok {
                    return Some(p);
                }
            }
            continue;
        }
        if version_in_path {
            return Some(p);
        }
    }
    None
}

pub fn find_in_path(exe_name: &str) -> Option<PathBuf> {
    let path_env = std::env::var("PATH").ok()?;
    for dir in std::env::split_paths(&path_env) {
        let p = dir.join(exe_name);
        if p.is_file() {
            return Some(p);
        }
    }
    None
}

pub fn find_rg(install_dir: &Path) -> Option<PathBuf> {
    let exe = if cfg!(windows) { "rg.exe" } else { "rg" };
    for base in [
        install_dir.join("deps").join(exe),
        install_dir.join(exe),
        default_install_dir().join("deps").join(exe),
    ] {
        if base.is_file() {
            return Some(base);
        }
    }
    find_in_path(exe)
}

pub fn find_java() -> Option<PathBuf> {
    if let Ok(j) = std::env::var("STAND_JAVA") {
        let p = PathBuf::from(j.trim());
        if p.is_file() {
            return Some(p);
        }
    }

    #[cfg(windows)]
    {
        if let Ok(local) = std::env::var("LOCALAPPDATA") {
            let pinned = PathBuf::from(&local)
                .join(".stand")
                .join("jdk-21")
                .join("bin")
                .join("java.exe");
            if pinned.is_file() {
                return Some(pinned);
            }
        }
        for base in [
            r"C:\Program Files\Eclipse Adoptium",
            r"C:\Program Files\Temurin",
            r"C:\Program Files\Java",
        ] {
            if let Ok(entries) = std::fs::read_dir(base) {
                let mut matches: Vec<PathBuf> = entries
                    .flatten()
                    .filter_map(|e| {
                        let name = e.file_name();
                        let s = name.to_string_lossy();
                        if s.starts_with("jdk-21") {
                            let exe = e.path().join("bin").join("java.exe");
                            if exe.is_file() {
                                return Some(exe);
                            }
                        }
                        None
                    })
                    .collect();
                matches.sort();
                if let Some(first) = matches.pop() {
                    return Some(first);
                }
            }
        }
    }

    #[cfg(not(windows))]
    {
        let home_jdk = resolve_data_root(None)
            .path
            .join("jdk-21")
            .join("bin")
            .join("java");
        if home_jdk.is_file() {
            return Some(home_jdk);
        }
        let default_pinned = user_home_dir()
            .join(".stand")
            .join("jdk-21")
            .join("bin")
            .join("java");
        if default_pinned.is_file() {
            return Some(default_pinned);
        }
    }

    if let Ok(jh) = std::env::var("JAVA_HOME") {
        let exe_name = if cfg!(windows) { "java.exe" } else { "java" };
        let p = PathBuf::from(jh.trim()).join("bin").join(exe_name);
        if p.is_file() {
            return Some(p);
        }
    }

    let exe_name = if cfg!(windows) { "java.exe" } else { "java" };
    if let Ok(path_env) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_env) {
            let p = dir.join(exe_name);
            if p.is_file() {
                return Some(p);
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "stand-cli-rs-test-{name}-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn current_version_takes_precedence_over_higher_jar() {
        let dir = temp_dir("curver");
        std::fs::write(dir.join("current-version"), "v2026.12.04-beta.1\n").unwrap();
        std::fs::write(dir.join("stand-assembly-2026.12.04-beta.1.jar"), b"a").unwrap();
        std::fs::write(dir.join("stand-assembly-2026.12.09-beta.4.jar"), b"b").unwrap();

        let jar = resolve_jar_in_dir(&dir, None).unwrap();
        assert_eq!(
            jar.file_name().unwrap().to_str().unwrap(),
            "stand-assembly-2026.12.04-beta.1.jar"
        );
        assert_eq!(resolve_version_in_dir(&dir, None), "2026.12.04-beta.1");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn winsort_selects_highest_jar_without_current_version() {
        let dir = temp_dir("winsort");
        std::fs::write(dir.join("stand-assembly-2026.12.06-beta.6.jar"), b"a").unwrap();
        std::fs::write(dir.join("stand-assembly-2026.12.09-beta.4.jar"), b"b").unwrap();
        std::fs::write(dir.join("nebflow-assembly-2026.11.30.4.jar"), b"c").unwrap();

        let jar = resolve_jar_in_dir(&dir, None).unwrap();
        assert_eq!(
            jar.file_name().unwrap().to_str().unwrap(),
            "stand-assembly-2026.12.09-beta.4.jar"
        );
        assert_eq!(resolve_version_in_dir(&dir, None), "2026.12.09-beta.4");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn isolated_home_refuses_default_port_fallback() {
        let dir = temp_dir("port-isolated");
        let err = resolve_port(None, &dir, true, Some(6138)).unwrap_err();
        assert!(err.contains("isolated home"));
        assert!(err.contains("--port"));

        std::fs::write(dir.join("stand.json"), r#"{"port": 51234}"#).unwrap();
        assert_eq!(resolve_port(None, &dir, true, Some(6138)).unwrap(), 51234);
        assert_eq!(resolve_port(Some(55555), &dir, true, None).unwrap(), 55555);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn default_home_uses_env_or_6138() {
        let dir = temp_dir("port-default");
        assert_eq!(resolve_port(None, &dir, false, Some(7777)).unwrap(), 7777);
        assert_eq!(resolve_port(None, &dir, false, None).unwrap(), 6138);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn appcds_validation_checks_version_and_jar_size() {
        let dir = temp_dir("appcds");
        let jar = dir.join("stand-assembly-2026.12.09-beta.4.jar");
        let java = dir.join("java");
        std::fs::write(&jar, b"dummy-jar-bytes").unwrap();
        std::fs::write(&java, b"dummy-java").unwrap();

        let jsa = dir.join("stand.jsa");
        std::fs::write(&jsa, b"jsa-content").unwrap();

        // Unversioned stand.jsa without .meta is rejected
        assert!(find_valid_appcds_archive(&dir, "2026.12.09-beta.4", &jar, &java).is_none());

        // Matching .meta is accepted
        write_appcds_meta(&jsa, "2026.12.09-beta.4", &jar, &java).unwrap();
        assert_eq!(
            find_valid_appcds_archive(&dir, "2026.12.09-beta.4", &jar, &java),
            Some(jsa.clone())
        );

        // Version mismatch is rejected
        assert!(find_valid_appcds_archive(&dir, "2026.12.10-beta.1", &jar, &java).is_none());

        // Invalidate removes both files
        invalidate_appcds_archive(&jsa);
        assert!(!jsa.exists());
        assert!(!appcds_meta_path(&jsa).exists());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
