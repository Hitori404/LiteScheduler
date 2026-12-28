"""Inside the test runner container, run as the same UID as core, never on the host."""

import json
import os
from pathlib import Path
import socket
import struct
import sys
import time
import unittest
import uuid


def receive(client, n):
    data = bytearray()
    while len(data) < n:
        chunk = client.recv(n - len(data))
        if not chunk:
            raise EOFError()
        data.extend(chunk)
    return data


def deadline(seconds):
    return struct.pack("!q", int((time.time() + seconds) * 1000))


def execute(script, args=(), budget=4, disconnect=False, renew=False, name="日报.py", stage_id=None):
    source = script.encode()
    fields = dict(size=len(source), arguments=args, name=name)
    if stage_id:
        fields["stageId"] = stage_id
    meta = json.dumps(fields, ensure_ascii=False).encode()
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(8)
        client.connect("/run/lite/runner.sock")
        until = deadline(budget)
        client.sendall(until + struct.pack("!I", len(meta)) + meta + source)
        launched = False
        while True:
            action = receive(client, 1)
            if action == b"!":
                with client.makefile("rb") as result:
                    return json.loads(result.read(4096))
            if action not in (b"G", b"?"):
                raise AssertionError("bad response")
            if launched and disconnect:
                return
            launched |= action == b"G"
            client.sendall(deadline(budget) if renew else until)


@unittest.skipUnless(sys.platform == "linux" and os.getuid() == 10001
                     and os.getenv("LITE_RUNNER_IT") == "1", "仅在专用的 Python 运行容器中执行")
class RunnerTests(unittest.TestCase):
    @unittest.skipUnless(os.getenv("LITE_RUNNER_SMALL_STAGE") == "1", "需要专用的 2 MiB 临时暂存卷")
    def test_full_volume_keeps_exit_status_and_logs(self):
        token = str(uuid.uuid4())
        directory = Path("/stage") / token
        script = """
from pathlib import Path
print("OK")
Path("output/large").write_bytes(b"x" * (3 * 1024 * 1024))
"""
        self.assertEqual(execute(script, stage_id=token)["exitCode"], 0)
        deadline = time.monotonic() + 5
        while (directory / "writing").exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        manifest = json.loads((directory / "manifest.json").read_text())
        self.assertIn("空间不足", manifest["reason"])
        self.assertEqual([f["kind"] for f in manifest["files"]], ["STDOUT", "STDERR"])
        self.assertEqual(manifest["files"][0]["preview"], "OK\n")

    def test_idle_probe_does_not_start_an_attempt(self):
        for _ in range(2):
            with socket.socket(socket.AF_UNIX) as client:
                client.settimeout(2)
                client.connect("/run/lite/runner.sock")
                client.sendall(struct.pack("!q", 0))
                self.assertEqual(receive(client, 1), b"R")
                self.assertEqual(client.recv(1), b"")
        self.assertEqual(execute("pass")["exitCode"], 0)

    @unittest.skipUnless(os.getenv("LITE_RUNNER_DNS_NAME"), "需要同一测试网络内的 DNS 对照服务")
    def test_docker_dns_reply_and_private_network_restriction(self):
        result = execute("""
import socket, sys
assert socket.getaddrinfo(sys.argv[1], 80, family=socket.AF_INET)
with socket.socket() as server:
    server.bind(('127.0.0.1', 0))
    server.listen(1)
    with socket.socket() as client:
        client.settimeout(1)
        assert client.connect_ex(server.getsockname()) != 0
""", [os.environ["LITE_RUNNER_DNS_NAME"]], budget=12)
        self.assertEqual(result["exitCode"], 0)

    def test_literal_arguments_private_directory_and_no_platform_credentials(self):
        result = execute("""
import os, sys, pathlib
assert sys.version_info[:2] == (3,14)
assert sys.argv[1:] == ["中文 参数", "", "--help", "$(echo unsafe)"]
assert os.getuid() != 0 and os.getuid() != 10001
assert not os.getenv("HOME") and not os.getenv("PATH")
assert pathlib.Path("output").is_dir()
assert not os.access("/stage",os.R_OK) and not os.access("/stage",os.W_OK)
for item in ["db-client", "mq-client", "program-client", "docker.sock", "lite/runner.sock"]:
    assert not os.access("/run/" + item, os.R_OK)
pathlib.Path("temporary").write_text("private")
raise SystemExit(19)
""", ["中文 参数", "", "--help", "$(echo unsafe)"])
        self.assertEqual(result["exitCode"], 19)
        self.assertGreaterEqual(result["endedAt"], result["startedAt"])
        clean = execute("import os; assert not os.path.exists('temporary')")
        self.assertEqual(clean["exitCode"], 0)

    def test_invalid_entry_never_starts_business(self):
        self.assertEqual(execute("def broken(:")["error"], "INVALID_ENTRY")

    def test_existing_resource_with_a_long_unicode_name(self):
        result = execute("raise SystemExit(23)", name="报" * 85 + ".py")
        self.assertEqual(result["exitCode"], 23)

    def test_expiry_lost_executor_and_renewal(self):
        script = """
import subprocess, sys, time
subprocess.Popen([sys.executable, "-c", "import time; time.sleep(50)"], start_new_session=True)
time.sleep(50)
"""
        for disconnect in (False, True):
            before = time.monotonic()
            try:
                execute(script, budget=1, disconnect=disconnect)
            except EOFError:
                pass
            self.assertLess(time.monotonic() - before, 2)
            self.assertEqual(execute("pass")["exitCode"], 0)
            self.assertFalse(any("Uid:\t65532\t" in Path(f"/proc/{pid}/status").read_text()
                                 for pid in os.listdir("/proc") if pid.isnumeric()))
        self.assertEqual(execute("import time; time.sleep(1.5)", budget=1, renew=True)["exitCode"], 0)


if __name__ == "__main__":
    unittest.main()
