"""在 Linux 临时目录中验证监督进程的收集规则，不启动业务脚本。"""

import errno
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from runner import runner


@unittest.skipUnless(os.name == "posix", "需要 Linux 文件类型")
class OutputTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        user = patch.object(runner, "SCRIPT_USER", os.getuid())
        user.start()
        self.addCleanup(user.stop)
        owner = patch.object(os, "fchown")
        owner.start()
        self.addCleanup(owner.stop)
        self.work = Path(temp.name)
        self.out = self.work / "output"
        self.out.mkdir()
        self.inode = self.out.stat().st_ino
        self.stage = self.work / "stage"
        self.stage.mkdir()
        self.logs = [self.work / "stdout", self.work / "stderr"]
        for i, log in enumerate(self.logs):
            log.write_bytes((f"{i}<b>中文</b>" * 9000).encode())

    def collect(self):
        runner.collect(self.stage, self.out, self.inode, self.logs)
        return json.loads((self.stage / "manifest.json").read_text())

    def test_only_new_regular_files_and_distinct_log_tails(self):
        source = self.work / "input.py"
        source.write_bytes(b"private")
        (self.out / "entry").symlink_to(source)
        (self.out / "elsewhere").symlink_to(self.work, target_is_directory=True)
        os.link(source, self.out / "hard")
        os.mkfifo(self.out / "pipe")
        sub = self.out / "sub"
        sub.mkdir()
        (sub / "report.csv").write_bytes(b"data")
        manifest = self.collect()
        self.assertIsNone(manifest["reason"])
        self.assertEqual([f["fileName"] for f in manifest["files"]], ["stdout.log", "stderr.log", "sub/report.csv"])
        for log, record in zip(self.logs, manifest["files"]):
            data = log.read_bytes()
            self.assertTrue(record["truncated"])
            self.assertEqual(record["preview"], data[-65536:].decode(errors="ignore"))
            self.assertEqual((self.stage / record["fileId"]).read_bytes(), data)

    def test_replaced_output_root_is_not_followed(self):
        self.out.rmdir()
        self.out.symlink_to(self.work)
        self.assertEqual(len(self.collect()["files"]), 2)

    def test_bytes_and_count_are_inclusive_and_excess_does_not_publish_a_partial_set(self):
        path = self.out / "file"
        with path.open("wb") as out:
            out.truncate(104857600)
        self.assertEqual(len(self.collect()["files"]), 3)
        with path.open("ab") as out:
            out.write(b"x")
        self.assertIn("104857600", self.collect()["reason"])
        path.unlink()
        for i in range(1000):
            (self.out / str(i)).touch()
        self.assertEqual(len(self.collect()["files"]), 1002)
        (self.out / "extra").touch()
        result = self.collect()
        self.assertIn("1000", result["reason"])
        self.assertEqual(len(result["files"]), 2)

    def test_full_disk_preserves_the_reason_and_does_not_publish_damaged_files(self):
        with patch.object(runner, "save_file", side_effect=OSError(errno.ENOSPC, "disk full")):
            manifest = self.collect()
        self.assertIn("空间不足", manifest["reason"])
        self.assertEqual(manifest["files"], [])
