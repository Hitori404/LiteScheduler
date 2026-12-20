"""用有明确结果的清单测试对账和延迟计算。"""

import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from benchmark import Analyze, CheckWindow, SourceRevision


class BenchmarkTests(unittest.TestCase):
    """检查单次压测的公开报告。"""

    def test_ArchiveDoesNotUseEnclosingRepositoryRevision(self):
        """解压部署包没有 Git 元数据时，不应误记外层仓库的版本或中止测量。"""
        with TemporaryDirectory() as folder:
            self.assertIsNone(SourceRevision(Path(folder)))

    def test_CompareManifestInBothDirections(self):
        """一个正常执行、一个漏跑、一条多余记录，不能只用行数或成功样本计算正确率。"""
        expected = {1: 10000, 2: 10000}
        rows = [{"job": 1, "due": 10000, "version": 1, "id": 31, "status": "SUCCESS",
                 "attempt": 1, "message": 52, "created": 10100, "sent": 10300, "start": 10200,
                 "finish": 10500, "starts": 1, "prints": 1, "publishes": 1, "result": "SUCCESS", "observed": 10150},
                {"job": 3, "due": 10000, "id": 32}]
        report = Analyze(expected, rows)
        self.assertEqual(report["missing"], [2])
        self.assertEqual(report["extra"], [32])
        self.assertEqual(report["notStarted"], [2])
        self.assertEqual(report["startP99"], 200)
        self.assertEqual(report["confirmP99"], 200)
        self.assertFalse(report["ok"])

    def test_DuplicateBusinessAndUnconfirmedMessageFailTheRun(self):
        """重发次数和业务日志分别统计，未确认消息不得当成成功。"""
        rows = [{"job": 12, "due": 2000, "version": 1, "id": 41, "status": "SUCCESS",
                 "attempt": 1, "message": 7, "created": 2050, "sent": None, "start": 2120,
                 "finish": 2180, "starts": 1, "prints": 2, "publishes": 3, "result": "SUCCESS", "observed": 2090}]
        report = Analyze({12: 2000}, rows)
        self.assertEqual(report["republished"], 2)
        self.assertEqual(report["unconfirmed"], 1)
        self.assertEqual(report["duplicateLogs"], [41])
        self.assertFalse(report["ok"])

    def test_NoEventsNeverReportZeroLatency(self):
        """完全没有观测时保留缺失编号，不能把无样本当作零延迟。"""
        result = Analyze({1: 1000}, [])
        self.assertIsNone(result["startP99"])
        self.assertIsNone(result["firstStartMs"])
        self.assertIsNone(result["drainMs"])
        self.assertEqual(result["unfinished"], [1])
        self.assertFalse(result["ok"])

    def test_OneUnpublishedMessageDoesNotOffsetAnotherResend(self):
        """首条发两次，第二条未发，仍应计一次重发和一次未确认。"""
        row = {"job": 1, "due": 10, "id": 5, "message": 9, "attempt": 1, "version": 1, "result": None,
               "publishes": 2, "starts": 0, "prints": 0, "status": "WAITING", "observed": 20,
               "start": None, "finish": None, "sent": 50, "created": 12}
        other = dict(row, job=2, id=6, message=10, publishes=0, sent=None)
        report = Analyze({1: 10, 2: 10}, [row, other])
        self.assertEqual(report["republished"], 1)
        self.assertEqual(report["unconfirmed"], 1)

    def test_CompletionAfterWindowIsStillPending(self):
        """最后一次采样未完成，即使稍后的数据库明细显示成功也不能宣告通过。"""
        report = {"expected": 2, "ok": True}
        CheckWindow(report, {"sent": 2, "done": 1}, [])
        self.assertFalse(report["ok"])
        self.assertEqual(report["pendingAtDeadline"], 1)

    def test_OrphanMessagesFailEvenWhenTheCountsAgree(self):
        """孤立消息不出现在计划连接的结果中，独立反查仍需使压测失败。"""
        report = {"expected": 1, "ok": True}
        CheckWindow(report, {"sent": 1, "done": 1}, ["message:82"])
        self.assertFalse(report["ok"])
        self.assertEqual(report["orphans"], ["message:82"])
