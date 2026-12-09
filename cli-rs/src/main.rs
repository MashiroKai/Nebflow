mod commands;
mod daemon;
mod http;
mod paths;
mod proc;
mod version;

use serde_json::json;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Route {
    Version,
    Help,
    Status,
    Health,
    Start,
    Stop { force: bool, tree: bool },
    Restart {
        hot: bool,
        force: bool,
        tree: bool,
        inline: bool,
    },
    Logs { args: Vec<String> },
    Doctor { args: Vec<String> },
    Update { args: Vec<String> },
    ConfigPath,
    Secrets { args: Vec<String> },
    Passthrough,
}

#[derive(Debug, Clone)]
pub struct ParsedCli {
    pub home: Option<String>,
    pub port: Option<u16>,
    pub json: bool,
    pub quiet: bool,
    pub no_browser: bool,
    pub route: Route,
    pub port_error: Option<String>,
}

pub fn parse_cli(raw_args: &[String]) -> ParsedCli {
    let mut home: Option<String> = None;
    let mut port: Option<u16> = None;
    let mut port_error: Option<String> = None;
    let mut json = false;
    let mut quiet = false;
    let mut no_browser = false;

    let mut has_version_flag = false;
    let mut has_help_flag = false;
    let mut force = false;
    let mut tree = false;
    let mut hot = false;
    let mut inline = false;

    let mut positional: Vec<String> = Vec::new();
    let mut sub_tail_args: Vec<String> = Vec::new();
    let mut in_sub_tail = false;

    let mut i = 0;
    while i < raw_args.len() {
        let a = &raw_args[i];
        if in_sub_tail {
            // Keep `--home`, `--port`, `--json` global, forward subcommand-specific flags.
            if a == "--home" && i + 1 < raw_args.len() {
                home = Some(raw_args[i + 1].clone());
                i += 2;
                continue;
            }
            if let Some(v) = a.strip_prefix("--home=") {
                home = Some(v.to_string());
                i += 1;
                continue;
            }
            if a == "--port" && i + 1 < raw_args.len() {
                match raw_args[i + 1].parse::<u16>() {
                    Ok(p) if p > 0 => port = Some(p),
                    _ => port_error = Some(format!("invalid --port value: {}", raw_args[i + 1])),
                }
                i += 2;
                continue;
            }
            if let Some(v) = a.strip_prefix("--port=") {
                match v.parse::<u16>() {
                    Ok(p) if p > 0 => port = Some(p),
                    _ => port_error = Some(format!("invalid --port value: {v}")),
                }
                i += 1;
                continue;
            }
            if a == "--json" {
                json = true;
                i += 1;
                continue;
            }
            if a == "--help" || a == "-h" {
                has_help_flag = true;
            }
            sub_tail_args.push(a.clone());
            i += 1;
            continue;
        }

        match a.as_str() {
            "--home" if i + 1 < raw_args.len() => {
                home = Some(raw_args[i + 1].clone());
                i += 2;
            }
            _ if a.starts_with("--home=") => {
                home = Some(a["--home=".len()..].to_string());
                i += 1;
            }
            "--port" if i + 1 < raw_args.len() => {
                match raw_args[i + 1].parse::<u16>() {
                    Ok(p) if p > 0 => port = Some(p),
                    _ => port_error = Some(format!("invalid --port value: {}", raw_args[i + 1])),
                }
                i += 2;
            }
            _ if a.starts_with("--port=") => {
                let v = &a["--port=".len()..];
                match v.parse::<u16>() {
                    Ok(p) if p > 0 => port = Some(p),
                    _ => port_error = Some(format!("invalid --port value: {v}")),
                }
                i += 1;
            }
            "--json" => {
                json = true;
                i += 1;
            }
            "--quiet" | "-q" => {
                quiet = true;
                i += 1;
            }
            "--no-browser" => {
                no_browser = true;
                i += 1;
            }
            "--version" | "-V" => {
                has_version_flag = true;
                i += 1;
            }
            "--help" | "-h" => {
                has_help_flag = true;
                i += 1;
            }
            "--force" => {
                force = true;
                i += 1;
            }
            "--tree" => {
                tree = true;
                i += 1;
            }
            "--hot" => {
                hot = true;
                i += 1;
            }
            "--inline" => {
                inline = true;
                i += 1;
            }
            _ if a.starts_with('-') => {
                // Unknown flag: if before command, still record; passthrough will receive full raw_args.
                i += 1;
            }
            _ => {
                if positional.is_empty()
                    && matches!(a.as_str(), "logs" | "doctor" | "update" | "secrets")
                {
                    in_sub_tail = true;
                }
                positional.push(a.clone());
                i += 1;
            }
        }
    }

    let route = if has_version_flag && positional.is_empty() {
        Route::Version
    } else if positional.is_empty() {
        Route::Help
    } else {
        match positional[0].as_str() {
            "version" => Route::Version,
            "help" if positional.len() == 1 => Route::Help,
            "help" => Route::Passthrough,
            "status" if !has_help_flag => Route::Status,
            "health" if !has_help_flag => Route::Health,
            "start" if !has_help_flag => Route::Start,
            "stop" if !has_help_flag => Route::Stop { force, tree },
            "restart" if !has_help_flag => Route::Restart {
                hot,
                force,
                tree,
                inline,
            },
            "logs" if !has_help_flag => Route::Logs {
                args: sub_tail_args,
            },
            "doctor" if !has_help_flag => Route::Doctor {
                args: sub_tail_args,
            },
            "update" if !has_help_flag => Route::Update {
                args: sub_tail_args,
            },
            "config"
                if !has_help_flag && positional.len() == 2 && positional[1] == "path" =>
            {
                Route::ConfigPath
            }
            "secrets"
                if !has_help_flag
                    && sub_tail_args.first().map(|s| s.as_str()) != Some("meta") =>
            {
                Route::Secrets {
                    args: sub_tail_args,
                }
            }
            _ => Route::Passthrough,
        }
    };

    ParsedCli {
        home,
        port,
        json,
        quiet,
        no_browser,
        route,
        port_error,
    }
}

fn main() {
    let raw_args: Vec<String> = std::env::args().skip(1).collect();
    let parsed = parse_cli(&raw_args);

    if let Some(err) = parsed.port_error {
        eprintln!("{err}");
        std::process::exit(1);
    }

    let code = match parsed.route {
        Route::Version => {
            let ver = paths::resolve_version();
            if parsed.json {
                println!("{}", json!({"version": ver}));
            } else if parsed.quiet {
                println!("{ver}");
            } else {
                println!("Stand {ver}");
            }
            0
        }
        Route::Help => {
            let ver = paths::resolve_version();
            commands::cmd_help(&ver)
        }
        Route::Status => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            match paths::resolve_port(
                parsed.port,
                &home.path,
                home.overridden,
                paths::env_gateway_port(),
            ) {
                Ok(port) => daemon::cmd_status(&home.path, port, parsed.json),
                Err(e) => {
                    eprintln!("{e}");
                    1
                }
            }
        }
        Route::Health => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            match paths::resolve_port(
                parsed.port,
                &home.path,
                home.overridden,
                paths::env_gateway_port(),
            ) {
                Ok(port) => daemon::cmd_health(&home.path, port, parsed.json),
                Err(e) => {
                    eprintln!("{e}");
                    1
                }
            }
        }
        Route::Start => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            match paths::resolve_port(
                parsed.port,
                &home.path,
                home.overridden,
                paths::env_gateway_port(),
            ) {
                Ok(port) => daemon::cmd_start(&home.path, port, parsed.no_browser, parsed.json),
                Err(e) => {
                    eprintln!("{e}");
                    1
                }
            }
        }
        Route::Stop { force, tree } => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            match paths::resolve_port(
                parsed.port,
                &home.path,
                home.overridden,
                paths::env_gateway_port(),
            ) {
                Ok(port) => daemon::cmd_stop(&home.path, port, force, tree, parsed.json),
                Err(e) => {
                    eprintln!("{e}");
                    1
                }
            }
        }
        Route::Restart {
            hot,
            force,
            tree,
            inline,
        } => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            match paths::resolve_port(
                parsed.port,
                &home.path,
                home.overridden,
                paths::env_gateway_port(),
            ) {
                Ok(port) => daemon::cmd_restart(
                    &home.path,
                    port,
                    parsed.no_browser,
                    hot,
                    force,
                    tree,
                    inline,
                    parsed.json,
                ),
                Err(e) => {
                    eprintln!("{e}");
                    1
                }
            }
        }
        Route::Logs { args } => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            commands::cmd_logs(&home.path, &args, parsed.json)
        }
        Route::Doctor { args } => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            let port = paths::resolve_port(
                parsed.port,
                &home.path,
                home.overridden,
                paths::env_gateway_port(),
            )
            .unwrap_or(paths::DEFAULT_PORT);
            commands::cmd_doctor(&home.path, port, &args, parsed.json)
        }
        Route::Update { args } => commands::cmd_update(&args, &raw_args, parsed.json),
        Route::ConfigPath => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            commands::cmd_config_path(&home.path, parsed.json)
        }
        Route::Secrets { args } => {
            let home = paths::resolve_data_root(parsed.home.as_deref());
            commands::cmd_secrets(&home.path, &args, parsed.json)
        }
        Route::Passthrough => commands::cmd_passthrough(&raw_args),
    };

    std::process::exit(code);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(xs: &[&str]) -> Vec<String> {
        xs.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn route_version_flags_and_subcommand() {
        assert_eq!(parse_cli(&args(&["version"])).route, Route::Version);
        assert_eq!(parse_cli(&args(&["--version"])).route, Route::Version);
        assert_eq!(parse_cli(&args(&["-V"])).route, Route::Version);
    }

    #[test]
    fn route_help_and_empty() {
        assert_eq!(parse_cli(&args(&[])).route, Route::Help);
        assert_eq!(parse_cli(&args(&["help"])).route, Route::Help);
        assert_eq!(parse_cli(&args(&["--help"])).route, Route::Help);
        assert_eq!(parse_cli(&args(&["-h"])).route, Route::Help);
        assert_eq!(parse_cli(&args(&["help", "recall"])).route, Route::Passthrough);
    }

    #[test]
    fn route_native_commands_with_global_flags() {
        let p = parse_cli(&args(&[
            "--home",
            "D:/tmp/h1",
            "--port=51234",
            "--no-browser",
            "start",
        ]));
        assert_eq!(p.home.as_deref(), Some("D:/tmp/h1"));
        assert_eq!(p.port, Some(51234));
        assert!(p.no_browser);
        assert_eq!(p.route, Route::Start);

        let s = parse_cli(&args(&["stop", "--force", "--tree"]));
        assert_eq!(
            s.route,
            Route::Stop {
                force: true,
                tree: true
            }
        );

        let l = parse_cli(&args(&["--home", "D:/tmp/h1", "logs", "tail", "-n", "20", "--grep", "ERR"]));
        assert_eq!(l.home.as_deref(), Some("D:/tmp/h1"));
        assert_eq!(
            l.route,
            Route::Logs {
                args: args(&["tail", "-n", "20", "--grep", "ERR"])
            }
        );
    }

    #[test]
    fn route_passthrough_for_jvm_commands() {
        assert_eq!(
            parse_cli(&args(&["recall", "--readonly", "planning"])).route,
            Route::Passthrough
        );
        assert_eq!(
            parse_cli(&args(&["secrets", "meta", "set", "foo"])).route,
            Route::Passthrough
        );
        assert_eq!(
            parse_cli(&args(&["secrets", "--help"])).route,
            Route::Passthrough
        );
        assert_eq!(
            parse_cli(&args(&["config", "validate"])).route,
            Route::Passthrough
        );
        assert_eq!(
            parse_cli(&args(&["config", "path", "--help"])).route,
            Route::Passthrough
        );
        assert_eq!(
            parse_cli(&args(&["memory-db", "stats"])).route,
            Route::Passthrough
        );
        assert_eq!(
            parse_cli(&args(&["doctor", "--help"])).route,
            Route::Passthrough
        );
    }

    #[test]
    fn route_config_path_and_secrets() {
        let cp = parse_cli(&args(&["--home", "D:/tmp/h2", "config", "path", "--json"]));
        assert_eq!(cp.home.as_deref(), Some("D:/tmp/h2"));
        assert!(cp.json);
        assert_eq!(cp.route, Route::ConfigPath);

        let sl = parse_cli(&args(&[
            "secrets",
            "list",
            "--keyword",
            "oss",
            "-t",
            "prod,cloud",
            "--json",
        ]));
        assert!(sl.json);
        assert_eq!(
            sl.route,
            Route::Secrets {
                args: args(&["list", "--keyword", "oss", "-t", "prod,cloud"])
            }
        );

        let ss = parse_cli(&args(&["secrets", "show", "--name", "aliyun-oss"]));
        assert_eq!(
            ss.route,
            Route::Secrets {
                args: args(&["show", "--name", "aliyun-oss"])
            }
        );
    }

    #[test]
    fn route_restart_doctor_update() {
        assert_eq!(
            parse_cli(&args(&["restart", "--hot"])).route,
            Route::Restart {
                hot: true,
                force: false,
                tree: false,
                inline: false
            }
        );
        assert_eq!(
            parse_cli(&args(&["doctor", "--fix", "--json"])).route,
            Route::Doctor {
                args: args(&["--fix"])
            }
        );
        assert_eq!(
            parse_cli(&args(&["update", "--beta", "--dry-run"])).route,
            Route::Update {
                args: args(&["--beta", "--dry-run"])
            }
        );
    }
}
