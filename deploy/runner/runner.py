"""One trusted script per runner. The supervisor is PID 1 in its own Linux PID namespace."""

import contextlib
import json
import os
from pathlib import Path
import select
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import time

CONTROL = Path("/run/lite")
SOCKET = CONTROL / "runner.sock"
WORK = Path("/work")
SCRIPT_USER = 65532


def remaining(limit):
    seconds = limit - time.monotonic()
    if seconds <= 0:
        raise TimeoutError()
    return seconds


def receive(connection, size, limit):
    result = bytearray()
    while len(result) < size:
        connection.settimeout(remaining(limit))
        block = connection.recv(size - len(result))
        if not block:
            raise EOFError()
        result.extend(block)
    return result


def lease(connection, previous, prompt=b""):
    if prompt:
        connection.settimeout(remaining(previous))
        connection.sendall(prompt)
    expires, = struct.unpack("!q", receive(connection, 8, previous))
    remaining(previous)
    if not prompt and expires == 0:
        connection.sendall(b"R")
        return None
    # core and runner share the host clock. Convert once so clock changes cannot extend a silent lease.
    limit = time.monotonic() + expires / 1000 - time.time()
    remaining(limit)
    return limit


def clean_children(process):
    # Children that created a new session become direct children of this PID 1 when their parent dies.
    if process.poll() is None:
        process.kill()
    process.wait()
    for _ in range(128):
        children = Path("/proc/1/task/1/children").read_text().split()
        if not children:
            return
        for pid in map(int, children):
            with contextlib.suppress(ProcessLookupError, ChildProcessError):
                os.kill(pid, signal.SIGKILL)
                os.waitpid(pid, 0)
    raise SystemExit("runner cannot guarantee a clean workspace")


def process(connection, limit, directory, command):
    remaining(limit)
    child = subprocess.Popen([sys.executable, "-I", "-B", "-S", *command],
                             user=SCRIPT_USER, group=SCRIPT_USER, extra_groups=[], env={},
                             cwd=directory, start_new_session=True, stdin=subprocess.DEVNULL,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    started = time.time_ns() // 1000
    try:
        # Observe process exit immediately, including for scripts shorter than the lease heartbeat.
        exited = os.pidfd_open(child.pid)
        try:
            while True:
                ready, _, _ = select.select([connection, exited], [], [], min(0.15, remaining(limit)))
                if connection in ready:
                    raise EOFError()
                if exited in ready:
                    return child.wait(), started, time.time_ns() // 1000, limit
                limit = lease(connection, limit, b"?")
        finally:
            os.close(exited)
    finally:
        try:
            clean_children(child)
        except OSError:
            raise SystemExit("runner cannot confirm process cleanup") from None


def execute(connection, directory, limit):
    length, = struct.unpack("!I", receive(connection, 4, limit))
    if not 0 < length <= 256 * 1024:
        raise ValueError()
    meta = json.loads(receive(connection, length, limit))
    name, args, left = meta["name"], meta["arguments"], meta["size"]
    if (not name.endswith(".py") or Path(name).name != name or "\\" in name or "\x00" in name
            or not isinstance(args, list) or not all(isinstance(s, str) and "\x00" not in s for s in args)
            or not isinstance(left, int) or left <= 0):
        raise ValueError()
    # The registry limits Unicode characters. Linux limits the encoded component length in bytes.
    if len(os.fsencode(name)) > os.pathconf(directory, "PC_NAME_MAX"):
        name = "entry.py"
    with (directory / name).open("xb") as script:
        while left > 0:
            block = receive(connection, min(left, 65536), limit)
            script.write(block)
            left -= len(block)
    (directory / name).chmod(0o444)
    (directory / "output").mkdir()
    os.chown(directory / "output", SCRIPT_USER, SCRIPT_USER)
    os.chown(directory, SCRIPT_USER, SCRIPT_USER)
    # Validate syntax as the restricted user. No business code runs until core reconfirms the lease.
    entry = "./" + name
    check = "import sys; compile(open(sys.argv[1], 'rb').read(), sys.argv[1], 'exec')"
    code, _, _, limit = process(connection, limit, directory, ["-c", check, entry])
    if code != 0:
        return {"error": "INVALID_ENTRY" if code == 1 else "PREPARE_FAILED"}
    limit = lease(connection, limit, b"G")
    code, start, end, _ = process(connection, limit, directory, [entry, *args])
    return {"exitCode": code, "startedAt": start, "endedAt": end}


def stop(*_):
    raise SystemExit(0)


def serve():
    if os.getpid() != 1 or os.getuid() != 0:
        raise SystemExit("requires a dedicated PID namespace")
    signal.signal(signal.SIGTERM, stop)
    os.umask(0o077)
    CONTROL.mkdir(exist_ok=True)
    os.chown(CONTROL, 0, 10001)
    CONTROL.chmod(0o710)
    WORK.chmod(0o711)
    SOCKET.unlink(missing_ok=True)
    with socket.socket(socket.AF_UNIX) as server:
        server.bind(str(SOCKET))
        os.chown(SOCKET, 0, 10001)
        SOCKET.chmod(0o660)
        server.listen(1)
        while True:
            connection, _ = server.accept()
            with connection:
                try:
                    limit = lease(connection, time.monotonic() + 2)
                except (EOFError, OSError):
                    continue
                if limit is None:
                    continue
                try:
                    with tempfile.TemporaryDirectory(dir=WORK) as scratch:
                        try:
                            result = execute(connection, Path(scratch), limit)
                        except (EOFError, OSError, ValueError, KeyError, TypeError, struct.error):
                            # Request failed. Do not expose arguments or output in supervisor logs.
                            continue
                except OSError:
                    raise SystemExit("runner cannot guarantee a clean workspace") from None
                try:
                    connection.settimeout(1)
                    connection.sendall(b"!" + json.dumps(result).encode())
                except OSError:
                    continue


if __name__ == "__main__":
    serve()
