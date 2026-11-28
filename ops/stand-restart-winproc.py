#!/usr/bin/env python3
"""stand-restart-winproc.py — Windows 进程原语（Windows adapter 的外部进程层）。

Why a helper instead of shell builtins: on Windows the shell has no lsof, MSYS `ps -o`
is unsupported, `kill` only signals MSYS-owned pids (measured: a live java.exe winpid
returns ESRCH), and there is no fork/setsid. This helper answers the same questions the
POSIX adapter answers with lsof/ps/kill/setsid — nothing about restart policy lives here.

Read-only surfaces unless the subcommand says otherwise:
  list                    "pid<TAB>ppid" for every process (tree snapshot input)
  alive PID               rc 0 = alive, rc 1 = dead/unknown
  ppid PID                parent pid
  etime PID               elapsed seconds since process creation
  cmdlall                 "pid<TAB>command line" for every process (one PowerShell call)
  cmdline PID             one command line (empty on failure — empty never means dead)
  term PID                graceful attempt (taskkill without /F); rc 0 = attempt made,
                          never a verdict — see graceful() for why no console event
  kill PID                TerminateProcess (the escalation rung)
  launch --outpid F --log L -- ARGV...     detached spawn (own group, no console)
  daemonize --outpid F --log L -- ARGV...  same, plus NEBFLOW_RESTART_DETACHED=1

Fail-closed discipline: an unanswerable question prints nothing / returns non-zero and
the caller must treat it as "unknown", never as "dead" or "free".
"""
import ctypes
from ctypes import wintypes
import os
import subprocess
import sys
import time

TH32CS_SNAPPROCESS = 0x00000002
INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
PROCESS_TERMINATE = 0x0001
SYNCHRONIZE = 0x00100000
STILL_ACTIVE = 259
CTRL_BREAK_EVENT = 1
ERROR_ACCESS_DENIED = 5

kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)


class PROCESSENTRY32W(ctypes.Structure):
    _fields_ = [
        ('dwSize', wintypes.DWORD),
        ('cntUsage', wintypes.DWORD),
        ('th32ProcessID', wintypes.DWORD),
        ('th32DefaultHeapID', ctypes.POINTER(ctypes.c_ulong)),
        ('th32ModuleID', wintypes.DWORD),
        ('cntThreads', wintypes.DWORD),
        ('th32ParentProcessID', wintypes.DWORD),
        ('pcPriClassBase', ctypes.c_long),
        ('dwFlags', wintypes.DWORD),
        ('szExeFile', wintypes.WCHAR * 260),
    ]


def snapshot():
    """[(pid, ppid, exe)] for every process; raises on an unusable snapshot."""
    kernel32.CreateToolhelp32Snapshot.restype = ctypes.c_void_p
    handle = kernel32.CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0)
    if handle == INVALID_HANDLE_VALUE or handle is None:
        raise OSError('CreateToolhelp32Snapshot failed: %s' % ctypes.get_last_error())
    rows = []
    try:
        entry = PROCESSENTRY32W()
        entry.dwSize = ctypes.sizeof(PROCESSENTRY32W)
        more = kernel32.Process32FirstW(ctypes.c_void_p(handle), ctypes.byref(entry))
        while more:
            rows.append((int(entry.th32ProcessID), int(entry.th32ParentProcessID),
                         entry.szExeFile))
            more = kernel32.Process32NextW(ctypes.c_void_p(handle), ctypes.byref(entry))
    finally:
        kernel32.CloseHandle(ctypes.c_void_p(handle))
    if not rows:
        raise OSError('empty process snapshot')
    return rows


def table():
    return {pid: ppid for pid, ppid, _ in snapshot()}


def alive(pid):
    handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE, False, pid)
    if not handle:
        # Access denied still means the process exists.
        return ctypes.get_last_error() == ERROR_ACCESS_DENIED
    try:
        code = wintypes.DWORD()
        if not kernel32.GetExitCodeProcess(ctypes.c_void_p(handle), ctypes.byref(code)):
            return False
        return code.value == STILL_ACTIVE
    finally:
        kernel32.CloseHandle(ctypes.c_void_p(handle))


def created_ms(pid):
    """Exact process creation instant in epoch milliseconds ('' when unreadable).

    Why a separate primitive: the restart identity must be "this boot", not "this
    version" — and the product does not always write a `.pid.meta` for every launch
    shape (a `--daemon-child` boot in an isolated home writes none). Process creation
    time is the only discriminator that exists for every process on this platform.
    """
    created = wintypes.FILETIME()
    exited = wintypes.FILETIME()
    kernel = wintypes.FILETIME()
    user = wintypes.FILETIME()
    handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not handle:
        return ''
    try:
        if not kernel32.GetProcessTimes(ctypes.c_void_p(handle), ctypes.byref(created),
                                        ctypes.byref(exited), ctypes.byref(kernel),
                                        ctypes.byref(user)):
            return ''
        stamp = (created.dwHighDateTime << 32) | created.dwLowDateTime
    finally:
        kernel32.CloseHandle(ctypes.c_void_p(handle))
    return str(int(stamp / 10_000 - 11644473600000))


def etime(pid):
    created = wintypes.FILETIME()
    exited = wintypes.FILETIME()
    kernel = wintypes.FILETIME()
    user = wintypes.FILETIME()
    handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not handle:
        return ''
    try:
        if not kernel32.GetProcessTimes(ctypes.c_void_p(handle), ctypes.byref(created),
                                        ctypes.byref(exited), ctypes.byref(kernel),
                                        ctypes.byref(user)):
            return ''
        stamp = (created.dwHighDateTime << 32) | created.dwLowDateTime
    finally:
        kernel32.CloseHandle(ctypes.c_void_p(handle))
    seconds = int(time.time() - (stamp / 10_000_000 - 11644473600))
    return str(max(0, seconds))


def cmdlines():
    """{pid: commandline} in one PowerShell call. Empty dict = unreadable (unknown)."""
    script = ('Get-CimInstance Win32_Process | '
              'ForEach-Object { "$($_.ProcessId)`t$($_.CommandLine)" }')
    try:
        done = subprocess.run(['powershell.exe', '-NoProfile', '-NonInteractive',
                               '-Command', script],
                              capture_output=True, text=True, timeout=60,
                              encoding='utf-8', errors='replace')
    except (OSError, subprocess.SubprocessError):
        return {}
    if done.returncode != 0:
        return {}
    rows = {}
    for line in done.stdout.splitlines():
        pid, sep, command = line.partition('\t')
        if sep and pid.strip().isdigit():
            rows[int(pid)] = command
    return rows


def terminate(pid):
    handle = kernel32.OpenProcess(PROCESS_TERMINATE | SYNCHRONIZE, False, pid)
    if not handle:
        return False
    try:
        if not kernel32.TerminateProcess(ctypes.c_void_p(handle), 1):
            return False
        kernel32.WaitForSingleObject(ctypes.c_void_p(handle), 5000)
        return True
    finally:
        kernel32.CloseHandle(ctypes.c_void_p(handle))


def graceful(pid):
    """Graceful *attempt*: taskkill without /F (WM_CLOSE to top-level windows).

    Measured (2026-11-28): a console control event is NOT used here. Its group id is
    only trustworthy when the target was created with CREATE_NEW_PROCESS_GROUP, and
    the instances this controller manages are spawned console-less (DETACHED_PROCESS),
    so they can never receive one. Worse, sending with group id 0 broadcasts to every
    process on the console the helper just attached to — that killed the caller's own
    shell tree in the first verification run.

    A console app (java, python) ignores WM_CLOSE, so this often does nothing; whether
    the instance really stopped is decided by the caller's process-table wait, and the
    existing TERM->KILL escalation rung is what actually stops it on Windows. Attempts
    are never a verdict.
    """
    try:
        subprocess.run(['taskkill', '/PID', str(pid)], capture_output=True, timeout=15)
    except (OSError, subprocess.SubprocessError):
        pass
    return True


CREATE_NEW_PROCESS_GROUP = 0x00000200
DETACHED_PROCESS = 0x00000008
CREATE_NO_WINDOW = 0x08000000


def spawn(argv, log, extra_env=None):
    """Detached spawn: own process group, no console, output to log; returns pid."""
    flags = DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP
    env = dict(os.environ)
    env.update(extra_env or {})
    sink = open(log, 'ab', buffering=0)
    try:
        child = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=sink,
                                 stderr=subprocess.STDOUT, creationflags=flags,
                                 close_fds=True, env=env)
    finally:
        sink.close()
    return child.pid


def option(argv, name):
    if name in argv:
        index = argv.index(name)
        if index + 1 < len(argv):
            return argv[index + 1]
    raise SystemExit('missing %s' % name)


def main(argv):
    if not argv:
        raise SystemExit(__doc__)
    command, rest = argv[0], argv[1:]
    if command == 'list':
        for pid, ppid, _ in snapshot():
            sys.stdout.write('%d\t%d\n' % (pid, ppid))
        return 0
    if command == 'alive':
        return 0 if alive(int(rest[0])) else 1
    if command == 'ppid':
        sys.stdout.write(str(table().get(int(rest[0]), '')) + '\n')
        return 0
    if command == 'etime':
        value = etime(int(rest[0]))
        sys.stdout.write(value + '\n')
        return 0 if value else 1
    if command == 'createdms':
        value = created_ms(int(rest[0]))
        sys.stdout.write(value + '\n')
        return 0 if value else 1
    if command == 'cmdlall':
        for pid, line in sorted(cmdlines().items()):
            sys.stdout.write('%d\t%s\n' % (pid, line.replace('\n', ' ')))
        return 0
    if command == 'cmdline':
        sys.stdout.write(cmdlines().get(int(rest[0]), '') + '\n')
        return 0
    if command == 'term':
        graceful(int(rest[0]))
        return 0
    if command == 'kill':
        return 0 if terminate(int(rest[0])) else 1
    if command in ('launch', 'daemonize'):
        outpid = option(rest, '--outpid')
        log = option(rest, '--log')
        if '--' not in rest:
            raise SystemExit('missing -- before argv')
        target = rest[rest.index('--') + 1:]
        if not target:
            raise SystemExit('empty argv')
        extra = {'NEBFLOW_RESTART_DETACHED': '1'} if command == 'daemonize' else {}
        pid = spawn(target, log, extra)
        with open(outpid, 'w', encoding='utf-8') as handle:
            handle.write(str(pid))
        return 0
    raise SystemExit('unknown subcommand: %s' % command)


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
