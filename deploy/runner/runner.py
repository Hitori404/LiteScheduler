"""One trusted script per runner. The supervisor is PID 1 in its own Linux PID namespace."""

import contextlib
import errno
import hashlib
import json
import stat
import uuid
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
STAGE = Path("/stage")
MAX_BYTES = int(os.getenv("LITE_ARTIFACT_BYTES", 100 * 1024 * 1024))
MAX_FILES = int(os.getenv("LITE_ARTIFACT_FILES", 1000))
if min(MAX_BYTES, MAX_FILES) <= 0:
    raise SystemExit("invalid artifact limits")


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


def process(connection, limit, directory, command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL):
    remaining(limit)
    child = subprocess.Popen([sys.executable, "-I", "-B", "-S", *command],
                             user=SCRIPT_USER, group=SCRIPT_USER, extra_groups=[], env={},
                             cwd=directory, start_new_session=True, stdin=subprocess.DEVNULL,
                             stdout=stdout, stderr=stderr)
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


def artifacts(output, inode):
    # All child processes have already been reaped. Never traverse a replacement root or a linked directory.
    if not output.exists() or output.is_symlink() or output.stat().st_ino != inode:
        return [], None
    files, size = [], 0
    pending = [output]
    while pending:
        for path in pending.pop().iterdir():
            info = path.lstat()
            if stat.S_ISDIR(info.st_mode):
                pending.append(path)
            elif stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == SCRIPT_USER:
                name = str(path.relative_to(output))
                if len(name) > 4096 or "\\" in name or not name.isprintable():
                    continue
                size += info.st_size
                files.append((path, "ARTIFACT", name))
                if len(files) > MAX_FILES:
                    return [], f"运行产物超过 {MAX_FILES} 个文件"
                if size > MAX_BYTES:
                    return [], f"运行产物超过 {MAX_BYTES} 字节"
    return files, None


@contextlib.contextmanager
def staged_file(target):
    stream = target.open("xb")
    try:
        with stream:
            yield stream
    except OSError:
        # Free the partial copy before writing the failure reason and the other files' metadata.
        target.unlink(missing_ok=True)
        raise


def save_file(stage, path, kind, name):
    file_id = str(uuid.uuid4())
    target = stage / file_id
    digest = hashlib.sha256()
    with path.open("rb") as src, staged_file(target) as dst:
        while block := src.read(65536):
            dst.write(block)
            digest.update(block)
        size = dst.tell()
        dst.flush()
        os.fsync(dst.fileno())
        os.fchown(dst.fileno(), 10001, 10001)
        record = dict(fileId=file_id, kind=kind, fileName=name, sizeBytes=size, sha256=digest.hexdigest(),
                      preview=None, truncated=False)
        if kind != "ARTIFACT":
            src.seek(max(0, size - 65536))
            tail = src.read(65536)
            if size > 65536:
                # Only the leading bytes of a split UTF-8 code point can be outside the window.
                start = 0
                while start < min(3, len(tail)) and tail[start] & 0xc0 == 0x80:
                    start += 1
                tail = tail[start:]
            record.update(preview=tail.decode("utf-8", errors="replace"), truncated=size > 65536)
        return record


def collect(stage, output, inode, logs):
    records, reason = [], None
    try:
        for path, kind in zip(logs, ("STDOUT", "STDERR")):
            records.append(save_file(stage, path, kind, kind.lower() + ".log"))
        files, reason = artifacts(output, inode)
        for file in files:
            records.append(save_file(stage, *file))
    except OSError as error:
        reason = "暂存空间不足" if error.errno == errno.ENOSPC else "文件收集或暂存失败"
    # The manifest is the commit point. Filenames from the script are never used as storage keys.
    temp = stage / "manifest.tmp"
    with temp.open("w", encoding="utf-8") as stream:
        json.dump(dict(files=records, reason=reason), stream, ensure_ascii=False)
        stream.flush()
        os.fsync(stream.fileno())
        os.fchown(stream.fileno(), 10001, 10001)
    temp.replace(stage / "manifest.json")


def prepare_stage(token):
    if not token or str(uuid.UUID(token)) != token:
        return None
    stage = STAGE / token
    try:
        stage.mkdir()
        os.chown(stage, 10001, 10001)
        (stage / "writing").touch()
        return stage
    except OSError:
        return None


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
    output = directory / "output"
    inode = output.stat().st_ino
    stage = prepare_stage(meta.get("stageId"))
    try:
        # Only the supervisor can open the log directory. The script inherits two write descriptors.
        with tempfile.TemporaryDirectory(dir=WORK) as scratch:
            logs = [Path(scratch) / name for name in ("stdout", "stderr")]
            with logs[0].open("xb") as stdout, logs[1].open("xb") as stderr:
                limit = lease(connection, limit, b"G")
                try:
                    code, start, end, _ = process(connection, limit, directory, [entry, *args], stdout, stderr)
                    # Deliver the result before doing any file copies, even when the volume is full.
                    connection.settimeout(1)
                    connection.sendall(b"!" + json.dumps(dict(exitCode=code, startedAt=start, endedAt=end)).encode())
                    connection.shutdown(socket.SHUT_WR)
                finally:
                    if stage:
                        with contextlib.suppress(OSError):
                            collect(stage, output, inode, logs)
    finally:
        if stage:
            (stage / "writing").unlink(missing_ok=True)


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
    if STAGE.is_dir():
        os.chown(STAGE, 0, 10001)
        STAGE.chmod(0o770)
        marker = STAGE / "volume"
        if not marker.exists():
            temp = STAGE / "volume.tmp"
            temp.write_text(str(uuid.uuid4()))
            os.chown(temp, 10001, 10001)
            temp.replace(marker)
        # A previous supervisor died before publishing its manifest.
        for writing in STAGE.glob("*/writing"):
            writing.unlink(missing_ok=True)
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
                    if result is not None:
                        connection.settimeout(1)
                        connection.sendall(b"!" + json.dumps(result).encode())
                except OSError:
                    continue


if __name__ == "__main__":
    serve()
