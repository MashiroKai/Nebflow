# Tasks

- [x] Make every command start on Windows: conditional `fcntl`/`msvcrt` import and a portable writer lock.
- [x] Split replacement semantics: atomic exchange on POSIX, named exclusive-window dance on Windows, with pre-window occupation refusal, in-place restore on failure, and evidence-preserving double-failure handling.
- [x] Add the JSONL mutation audit (success/refusal/failure) and junction rejection.
- [x] Extend the fixture install suite (mechanism naming, audit shape, Windows lock/occupation/junction, rename-failure restore/preserve) and run it against disposable roots on Windows.
- [ ] Author review and landing; #3459 decides whether to adopt this path for the live Kai Research 1.3.0 upgrade — production cutover is out of scope here.
