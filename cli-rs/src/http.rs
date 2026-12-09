use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::time::Duration;

use serde_json::Value;

#[derive(Debug, Clone)]
pub struct HealthResponse {
    pub status: String,
    pub phase: Option<String>,
    pub version: Option<String>,
    pub providers: BTreeMap<String, String>,
    pub search_status: String,
    pub raw: Value,
}

impl HealthResponse {
    pub fn is_ok(&self) -> bool {
        self.status.eq_ignore_ascii_case("ok")
    }
}

pub fn tcp_connect_accepted(port: u16, timeout: Duration) -> bool {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    TcpStream::connect_timeout(&addr, timeout).is_ok()
}

pub fn get_json(
    port: u16,
    path: &str,
    token: Option<&str>,
    timeout: Duration,
) -> Result<(u16, Value), String> {
    request_json("GET", port, path, None, token, timeout)
}

pub fn post_json(
    port: u16,
    path: &str,
    body: &str,
    token: Option<&str>,
    timeout: Duration,
) -> Result<(u16, Value), String> {
    request_json("POST", port, path, Some(body), token, timeout)
}

fn request_json(
    method: &str,
    port: u16,
    path: &str,
    body: Option<&str>,
    token: Option<&str>,
    timeout: Duration,
) -> Result<(u16, Value), String> {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let connect_timeout = timeout.min(Duration::from_millis(20));
    let mut stream = TcpStream::connect_timeout(&addr, connect_timeout)
        .map_err(|e| format!("connect 127.0.0.1:{port}: {e}"))?;
    let _ = stream.set_read_timeout(Some(timeout));
    let _ = stream.set_write_timeout(Some(timeout));

    let mut req = format!(
        "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\nAccept: application/json\r\n"
    );
    if let Some(tok) = token {
        if !tok.is_empty() {
            req.push_str(&format!("Authorization: Bearer {tok}\r\n"));
        }
    }
    if let Some(b) = body {
        req.push_str("Content-Type: application/json\r\n");
        req.push_str(&format!("Content-Length: {}\r\n", b.len()));
    }
    req.push_str("\r\n");
    if let Some(b) = body {
        req.push_str(b);
    }

    stream
        .write_all(req.as_bytes())
        .map_err(|e| format!("write request: {e}"))?;

    let mut buf = Vec::with_capacity(4096);
    stream
        .read_to_end(&mut buf)
        .map_err(|e| format!("read response: {e}"))?;

    parse_http_json_response(&buf)
}

pub fn parse_http_json_response(raw: &[u8]) -> Result<(u16, Value), String> {
    let sep = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| "malformed HTTP response (missing header terminator)".to_string())?;

    let header_str = std::str::from_utf8(&raw[..sep])
        .map_err(|e| format!("invalid UTF-8 in HTTP headers: {e}"))?;
    let mut lines = header_str.lines();
    let status_line = lines
        .next()
        .ok_or_else(|| "empty HTTP status line".to_string())?;
    let status_code = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or_else(|| format!("invalid HTTP status line: {status_line}"))?;

    let is_chunked = lines.any(|l| {
        let lower = l.to_ascii_lowercase();
        lower.starts_with("transfer-encoding:") && lower.contains("chunked")
    });

    let body_bytes = &raw[sep + 4..];
    let decoded = if is_chunked {
        decode_chunked(body_bytes)?
    } else {
        body_bytes.to_vec()
    };

    let body_str = std::str::from_utf8(&decoded)
        .map_err(|e| format!("invalid UTF-8 in HTTP body: {e}"))?
        .trim();
    if body_str.is_empty() {
        return Ok((status_code, Value::Null));
    }
    let val: Value =
        serde_json::from_str(body_str).map_err(|e| format!("invalid JSON response: {e}"))?;
    Ok((status_code, val))
}

fn decode_chunked(mut data: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    while let Some(pos) = data.windows(2).position(|w| w == b"\r\n") {
        let size_line = std::str::from_utf8(&data[..pos])
            .map_err(|e| format!("invalid chunk header: {e}"))?;
        let size_hex = size_line.split(';').next().unwrap_or("").trim();
        let size = usize::from_str_radix(size_hex, 16)
            .map_err(|e| format!("invalid chunk size '{size_hex}': {e}"))?;
        data = &data[pos + 2..];
        if size == 0 {
            break;
        }
        if data.len() < size {
            out.extend_from_slice(data);
            break;
        }
        out.extend_from_slice(&data[..size]);
        data = &data[size..];
        if data.starts_with(b"\r\n") {
            data = &data[2..];
        }
    }
    Ok(out)
}

pub fn parse_health_json(val: Value) -> Result<HealthResponse, String> {
    let obj = val
        .as_object()
        .ok_or_else(|| "health payload is not a JSON object".to_string())?;
    let status = obj
        .get("status")
        .and_then(|v| v.as_str())
        .ok_or_else(|| "health payload missing 'status'".to_string())?
        .to_string();
    let phase = obj
        .get("phase")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());
    let version = obj
        .get("version")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());

    let mut providers = BTreeMap::new();
    if let Some(p_obj) = obj.get("providers").and_then(|v| v.as_object()) {
        for (k, v) in p_obj {
            let state = v
                .as_str()
                .map(|s| s.to_string())
                .unwrap_or_else(|| v.to_string());
            providers.insert(k.clone(), state);
        }
    }

    let search_status = obj
        .get("search")
        .and_then(|v| v.get("status"))
        .and_then(|v| v.as_str())
        .unwrap_or("unreadable")
        .to_string();

    Ok(HealthResponse {
        status,
        phase,
        version,
        providers,
        search_status,
        raw: val,
    })
}

pub fn check_health(port: u16, token: Option<&str>, timeout: Duration) -> Option<HealthResponse> {
    let (code, val) = get_json(port, "/api/health", token, timeout).ok()?;
    if code != 200 {
        return None;
    }
    let parsed = parse_health_json(val).ok()?;
    if parsed.is_ok() {
        Some(parsed)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_plain_health_ok_warming_and_ready() {
        let raw = b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"status\":\"ok\",\"phase\":\"warming\",\"version\":\"2026.12.09-beta.4\"}";
        let (code, val) = parse_http_json_response(raw).unwrap();
        assert_eq!(code, 200);
        let h = parse_health_json(val).unwrap();
        assert!(h.is_ok());
        assert_eq!(h.phase.as_deref(), Some("warming"));
        assert_eq!(h.version.as_deref(), Some("2026.12.09-beta.4"));
    }

    #[test]
    fn parses_chunked_health_response() {
        let body = r#"{"status":"ok","phase":"ready","providers":{"openai/gpt-4":"up"},"search":{"status":"unconfigured"}}"#;
        let chunk = format!("{:x}\r\n{}\r\n0\r\n\r\n", body.len(), body);
        let raw = format!(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n{chunk}"
        );
        let (code, val) = parse_http_json_response(raw.as_bytes()).unwrap();
        assert_eq!(code, 200);
        let h = parse_health_json(val).unwrap();
        assert!(h.is_ok());
        assert_eq!(h.phase.as_deref(), Some("ready"));
        assert_eq!(h.providers.get("openai/gpt-4").map(|s| s.as_str()), Some("up"));
        assert_eq!(h.search_status, "unconfigured");
    }
}
