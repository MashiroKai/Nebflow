use std::path::Path;

/// Strip any leading `v` or `V` prefix from a version string.
pub fn normalize_version(raw: &str) -> String {
    let trimmed = raw.trim();
    trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed)
        .to_string()
}

/// Extract version string (without `v` prefix) from a JAR filename such as:
/// `stand-assembly-2026.12.09-beta.4.jar` -> `Some("2026.12.09-beta.4")`
/// `nebflow-assembly-2026.12.09.jar` -> `Some("2026.12.09")`
pub fn extract_version_from_jar_name(file_name: &str) -> Option<String> {
    let idx = file_name.find("-assembly-")?;
    let rest = &file_name[idx + "-assembly-".len()..];
    let ver = rest.strip_suffix(".jar")?;
    if ver.is_empty() {
        return None;
    }
    Some(normalize_version(ver))
}

/// Compute a sortable key matching `stand.cmd`'s WINSORT v1 algorithm:
/// `Y.M.D[.seq]` or `Y.M.D-beta.seq` -> `(year, month, day, is_release, seq)`.
/// Non-beta releases sort higher than `-beta.N` for the same `Y.M.D` if seq is equal,
/// and within `stand.cmd` `k{Y:04}{M:03}{D:03}{seq:06}`:
/// Note: in `stand.cmd`, `seq` defaults to `0` for release or `N` for `beta.N` or `4th` segment.
/// We preserve exact `stand.cmd` winsort key ordering `(Y, M, D, seq)` so JAR selection
/// matches `stand.cmd` 100%, with release > beta only if needed, or exact `k{Y:04}{M:03}{D:03}{seq:06}`.
pub fn winsort_key(ver: &str) -> Option<String> {
    let ver = normalize_version(ver);
    let (core, tail) = match ver.split_once('-') {
        Some((c, t)) => (c, Some(t)),
        None => (ver.as_str(), None),
    };

    let mut seq: u32 = 0;
    if let Some(t) = tail {
        let lower = t.to_ascii_lowercase();
        let rest = lower.strip_prefix("beta.")?;
        seq = rest.parse::<u32>().ok()?;
    }

    let parts: Vec<&str> = core.split('.').collect();
    if parts.len() < 3 || parts.len() > 4 {
        return None;
    }
    let y: u32 = parts[0].parse().ok()?;
    let m: u32 = parts[1].parse().ok()?;
    let d: u32 = parts[2].parse().ok()?;
    if parts.len() == 4 {
        if let Ok(s4) = parts[3].parse::<u32>() {
            seq = s4;
        } else {
            return None;
        }
    }

    if y > 9999 || m > 999 || d > 999 || seq > 999_999 {
        return None;
    }

    Some(format!("k{y:04}{m:03}{d:03}{seq:06}"))
}

/// Read `current-version` from `install_dir`, returning a normalized version without `v` prefix.
pub fn read_current_version_file(install_dir: &Path) -> Option<String> {
    let p = install_dir.join("current-version");
    let content = std::fs::read_to_string(p).ok()?;
    for line in content.lines() {
        let trimmed = line.trim();
        if !trimmed.is_empty() {
            return Some(normalize_version(trimmed));
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strip_v_prefix() {
        assert_eq!(normalize_version("v2026.12.09-beta.4"), "2026.12.09-beta.4");
        assert_eq!(normalize_version("V2026.12.09"), "2026.12.09");
        assert_eq!(normalize_version("  2026.12.09-beta.4 \n"), "2026.12.09-beta.4");
    }

    #[test]
    fn extract_jar_version() {
        assert_eq!(
            extract_version_from_jar_name("stand-assembly-2026.12.09-beta.4.jar").as_deref(),
            Some("2026.12.09-beta.4")
        );
        assert_eq!(
            extract_version_from_jar_name("nebflow-assembly-v2026.12.01.jar").as_deref(),
            Some("2026.12.01")
        );
        assert_eq!(extract_version_from_jar_name("other.jar"), None);
    }

    #[test]
    fn winsort_ordering() {
        let k1 = winsort_key("2026.12.06-beta.5").unwrap();
        let k2 = winsort_key("2026.12.06-beta.6").unwrap();
        let k3 = winsort_key("2026.12.09-beta.4").unwrap();
        let k4 = winsort_key("2026.11.30.4").unwrap();
        assert!(k4 < k1);
        assert!(k1 < k2);
        assert!(k2 < k3);
    }
}
