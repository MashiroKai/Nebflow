## MODIFIED Requirements

### Requirement: [MSRF-REQ-002] Bounded social message search scans the latest window
`SocialSearchScan.search` SHALL prioritize the latest message window (~2000 message IDs per conversation) by probing the tail message ID when a conversation exceeds one page, collecting all matching hits within the window rather than stopping on the first hit, and accurately reporting `truncated`.

#### Scenario: [MSRF-SCN-002] Conversation exceeding 2000 messages finds recent hits
- **WHEN** a conversation contains more than 2000 messages and a matching message is among the newest messages
- **THEN** `SocialSearchScan.search` probes to the tail ID, scans the latest window, returns the recent hit(s), and sets `truncated = true`

#### Scenario: [MSRF-SCN-003] Active conversations prioritized before cap
- **WHEN** `FriendService.searchSocialByScope` has more than 24 matching friend/group conversations
- **THEN** it sorts candidates by recent activity descending before passing IDs to `SocialSearchScan.search`, and `truncated` is `true`
