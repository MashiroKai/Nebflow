## ADDED Requirements

### Requirement: [OPA-REQ-001] Opening a registered project in a host application

The project workspace button SHALL offer an accessible destination menu keeping built-in opening available (including for remote-device projects). Installed host apps SHALL be discovered and unavailable ones omitted; unsupported hosts retain built-in opening. The authenticated launch endpoint SHALL accept project identity and destination, validate the real absolute path against the registered local project workspace, and invoke an argument array without a shell.

#### Scenario: [OPA-SCN-001] Menu and launch

- **WHEN** the destination menu is opened and an installed application is chosen
- **THEN** the menu stays inside the viewport, Escape and an outside click dismiss it and restore focus, and the launch goes through the validated endpoint

#### Scenario: [OPA-SCN-002] Rejected path

- **WHEN** the launch endpoint is asked for a path that is not the registered project's real workspace
- **THEN** the request is refused and nothing is launched
