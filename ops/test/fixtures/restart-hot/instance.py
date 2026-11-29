#!/usr/bin/env python3
"""restart-hot fixture instance — 假实例（只回答就绪探针，不做任何产品行为）。

被假 sbt（fake-sbt.sh）起成「被接管的旧实例」或「新腿」，用来在隔离端口上验证
编排的顺序与不双活；不加载产品代码、不连 provider、不读凭据。

行为:
  - 收到 TERM/SIGBREAK/CTRL_C 时先落一条 term 事件（时间戳），再按 DRAIN 秒后退出
    ——这样「旧实例在准备好前不退」与「退出时刻晚于 canary 就绪」可被时间线核对。
  - Windows 上若被 TerminateProcess（无控制台可送 CTRL_BREAK）打断，term 事件不会出现：
    这是平台事实，由报告如实记录，不在这里伪造。
  - 监听失败（端口被占）立即退出非 0 —— 双活会被探针直接抓到。
"""
import json
import os
from pathlib import Path
import signal
import socket
import subprocess
import sys
import threading
import time

def fixture_root():
    """Accept both spellings: the fixture may be launched from bash (Cygwin path) or by
    a native interpreter (Windows path). Convert through cygpath so both agree."""
    raw = os.environ['FIXTURE_ROOT']
    if os.name == 'nt' and raw.startswith('/'):
        try:
            done = subprocess.run(['cygpath', '-w', raw], capture_output=True, text=True)
            raw = done.stdout.strip() or raw
        except OSError:
            pass
    return Path(raw)


FIXTURE = fixture_root()
ROLE = os.environ.get('FIXTURE_ROLE', 'instance')
DRAIN = float(os.environ.get('FIXTURE_DRAIN', '0.5'))


def record(event, **fields):
    row = dict(event=event, role=ROLE, pid=os.getpid(), t=time.time(), **fields)
    with (FIXTURE / 'timeline.jsonl').open('a', encoding='utf-8') as handle:
        handle.write(json.dumps(row) + '\n')
        handle.flush()


def port_from(argv):
    for index, value in enumerate(argv):
        if value == '--port' and index + 1 < len(argv):
            return int(argv[index + 1])
    raise SystemExit('missing --port')


def serve(port):
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    # No SO_REUSEADDR: a second listener on the same port must fail loudly, so the
    # fixture itself enforces "never two live instances" instead of trusting the driver.
    server.bind(('127.0.0.1', port))
    server.listen(16)
    server.settimeout(0.2)
    record('ready', port=port)
    while True:
        if (FIXTURE / 'stop').exists():
            record('stop-file', port=port)
            return
        try:
            connection, _ = server.accept()
        except socket.timeout:
            continue
        with connection:
            connection.settimeout(2.0)
            try:
                request = connection.recv(4096)
            except socket.timeout:
                request = b''
            line = request.split(b'\r\n', 1)[0]
            if line.startswith(b'GET /api/sessions'):
                body = b'[]'
                connection.sendall(b'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n'
                                   b'Content-Length: ' + str(len(body)).encode() +
                                   b'\r\nConnection: close\r\n\r\n' + body)
            else:
                connection.sendall(b'HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n'
                                   b'Connection: close\r\n\r\n')


def main(argv):
    port = port_from(argv)
    record('start', port=port)

    def stop(signum, _frame):
        record('term', port=port, signal=int(signum))
        time.sleep(DRAIN)
        record('exit', port=port, how='signal')
        os._exit(0)

    for name in ('SIGTERM', 'SIGINT', 'SIGBREAK'):
        number = getattr(signal, name, None)
        if number is not None:
            try:
                signal.signal(number, stop)
            except (OSError, ValueError):
                pass
    try:
        serve(port)
    except OSError as error:
        record('bind-failed', port=port, error=str(error))
        raise SystemExit(3)
    record('exit', port=port, how='stop-file')


if __name__ == '__main__':
    main(sys.argv[1:])
