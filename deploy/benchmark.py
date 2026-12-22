"""独立 Compose 环境的单、双实例全链路基准，时间单位为 MySQL UTC 毫秒。"""

import argparse
import json
import math
import os
import statistics
import threading
import re
import shutil
import subprocess
import time
import uuid
from collections import Counter
from pathlib import Path

from cluster import Cancelled, Cluster, Command, root
from report import RoundName, WriteReport, shapes

# 在独立库反查缺少上游记录的输出，以免从计划出发的连接漏掉异常行。
orphanSql = """
    SELECT CONCAT('execution:',e.execution_id) FROM job_execution e
    LEFT JOIN scheduler_job j ON j.job_id=e.job_id WHERE j.job_id IS NULL
    UNION ALL
    SELECT CONCAT('message:',o.message_id) FROM job_outbox o
    LEFT JOIN job_execution e ON e.execution_id=o.execution_id WHERE e.execution_id IS NULL
    UNION ALL
    SELECT CONCAT('attempt:',a.execution_id,':',a.attempt_no) FROM job_attempt a
    LEFT JOIN job_outbox o ON o.execution_id=a.execution_id AND o.attempt_no=a.attempt_no
    WHERE o.message_id IS NULL
    UNION ALL
    SELECT CONCAT('event:',b.event_id) FROM benchmark_event b
    LEFT JOIN job_outbox o ON b.message_id=o.message_id AND b.execution_id=o.execution_id
        AND b.attempt_no=o.attempt_no WHERE o.message_id IS NULL
"""


def Percentile(values, percentile):
    """从真实观测值中取最近秩分位数，无样本时返回空。"""
    if not values:
        return None
    return sorted(values)[math.ceil(len(values) * percentile / 100) - 1]


def Analyze(expected, rows):
    """把独立计划清单与执行、尝试、消息和业务事件逐条核对，返回可序列化的指标和异常编号。"""
    issues = {name: [] for name in ("missing", "extra", "duplicates", "missingMessages",
                                     "notStarted", "unfinished", "badVersion", "badEvents", "duplicateLogs")}
    executions = {}
    starts = {}
    finishes = {}
    observed = {}
    confirmations = {}
    messages = set()
    republished = 0
    retries = 0
    timeouts = 0
    success = set()
    # 每行对应一次尝试。按执行编号记录首次业务启动，按消息编号统计唯一确认。
    for row in rows:
        job = row["job"]
        execution = row["id"]
        if not execution:
            continue
        if job not in expected or row["due"] != expected[job]:
            issues["extra"].append(execution)
            continue
        if job in executions and executions[job] != execution:
            issues["duplicates"].append(execution)
            continue
        executions[job] = execution
        if row["version"] != 1:
            issues["badVersion"].append(job)
        if not row["message"]:
            issues["missingMessages"].append(execution)
            continue
        messages.add(row["message"])
        republished += max(0, row["publishes"] - 1)
        if row["sent"] is not None:
            confirmations[row["message"]] = row["sent"] - row["created"]
        if row["attempt"] == 1:
            if row["observed"] is not None:
                observed[job] = row["observed"] - row["due"]
        else:
            retries += 1
        if row.get("timeout"):
            timeouts += 1
        if row["start"] is not None:
            starts[job] = min(row["start"], starts.get(job, row["start"]))
        if row["starts"] > 1 or row["prints"] > 1:
            issues["duplicateLogs"].append(execution)
        if (not row["publishes"] or row["prints"] != row["starts"] or row["attempt"] > 3
                or row["status"] != "SUCCESS" or not row["sent"]):
            issues["badEvents"].append(execution)
        if row["status"] == "SUCCESS" and row["result"] == "SUCCESS" and row["finish"] is not None:
            success.add(job)
            finishes[job] = row["finish"]

    jobs = set(expected)
    issues["missing"] = sorted(jobs - executions.keys())
    issues["notStarted"] = sorted(jobs - starts.keys())
    issues["unfinished"] = sorted(jobs - success)
    latencies = []
    # 不给未启动任务填入零延迟，另列编号。
    for job, start in starts.items():
        latencies.append(start - expected[job])
    first = min(expected.values())
    last = max(expected.values())
    end = max(finishes.values()) if finishes else None
    duration = max(1, end - first) if end is not None else None
    result = dict(issues)
    result.update(expected=len(jobs), scheduled=len(executions), confirmed=len(confirmations),
                  started=len(starts), completed=len(success), retries=retries, timeouts=timeouts,
                  republished=republished, unconfirmed=len(messages) - len(confirmations),
                  scheduleP50=Percentile(list(observed.values()), 50),
                  scheduleP95=Percentile(list(observed.values()), 95),
                  scheduleP99=Percentile(list(observed.values()), 99),
                  confirmP99=Percentile(list(confirmations.values()), 99),
                  startP50=Percentile(latencies, 50), startP95=Percentile(latencies, 95),
                  startP99=Percentile(latencies, 99), firstStartMs=min(starts.values()) - first if starts else None,
                  lastStartMs=max(starts.values()) - first if starts else None,
                  drainMs=max(0, end - last) if not issues["unfinished"] else None, durationMs=duration,
                  completedPerSecond=round(len(success) * 1000 / duration, 2) if duration else None)
    result["ok"] = not any(issues.values()) and len(observed) == len(expected) and not retries
    return result


def CheckWindow(report, lastSample, orphans):
    """以截止前的末次采样和独立反查结果补充报告，禁止事后完成覆盖超时。"""
    report["pendingAtDeadline"] = max(0, report["expected"] - lastSample["done"])
    report["unconfirmedAtDeadline"] = max(0, report["expected"] - lastSample["sent"])
    report["orphans"] = orphans
    report["ok"] = (report["ok"] and lastSample["sent"] == lastSample["done"] == report["expected"]
                    and not orphans)


def Save(path, value):
    """用 UTF-8 保存原始数据、独立清单或核对报告。"""
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


def Prepare(cluster, count, seconds, folder):
    """按输入序号分配到期秒数，先保存每个自增编号的预期结果，再提交整批任务。"""
    prefix = "bench" + uuid.uuid4().hex[:12]
    start = int(cluster.Query("SELECT UNIX_TIMESTAMP()")[0]) + 2
    values = []
    schedule = {}
    # 负载由 Python 独立生成，避免根据调度输出倒推预期。
    for index in range(count):
        due = start + index * seconds // count
        name = f"{prefix}-{index}"
        schedule[name] = due * 1000
        values.append(f"('{name}',DATE_FORMAT(FROM_UNIXTIME({due})+INTERVAL 8 HOUR,'%s %i %H * * *'),"
                      f"FROM_UNIXTIME({due}),-1)")
    cluster.Query("START TRANSACTION")
    # 分块发送，避免一次 SQL 超出服务器的单包限制。
    for offset in range(0, count, 500):
        cluster.Query("INSERT INTO scheduler_job (job_name,cron_expression,next_fire_time,shard_id) VALUES "
                      + ",".join(values[offset:offset + 500]))
    rows = cluster.Query(f"""
        UPDATE scheduler_job SET shard_id=MOD(CRC32(CAST(job_id AS CHAR)),16)
        WHERE job_name LIKE '{prefix}-%' AND shard_id=-1;
        SELECT job_id,job_name FROM scheduler_job WHERE job_name LIKE '{prefix}-%' ORDER BY job_id
    """)
    expected = {}
    # 只从计划表读取 MySQL 生成的编号，时间取自写入前的独立清单。
    for row in rows:
        job, name = row.split("\t")
        expected[int(job)] = schedule[name]
    if len(expected) != count:
        raise RuntimeError("输入数量不符")
    Save(folder / "manifest.json", {"initialVersion": 0, "expectedStatus": "SUCCESS", "jobs": expected})
    if int(cluster.Query("SELECT UNIX_TIMESTAMP()")[0]) >= start:
        cluster.Query("ROLLBACK")
        raise RuntimeError("准备时间超过提前量，请减少单轮计划数或增大提前量")
    cluster.Query("COMMIT")
    return expected


def Observe(cluster, expected, timeout, progress=None):
    """记录首次同时可见的执行与首次消息，以及各采样点到期未完成的任务数。"""
    lower, upper = min(expected), max(expected)
    deadline = time.monotonic() + timeout
    observed = {}
    samples = []
    sql = f"""
        SELECT CAST(UNIX_TIMESTAMP(NOW(6))*1000 AS DECIMAL(20,3)),
               e.execution_id,e.job_id,e.status,o.status,a.finished_at IS NOT NULL,e.shard_id
        FROM (SELECT 1) anchor LEFT JOIN job_execution e ON e.job_id BETWEEN {lower} AND {upper}
        LEFT JOIN job_outbox o ON e.execution_id=o.execution_id AND o.attempt_no=1
        LEFT JOIN job_attempt a ON a.execution_id=e.execution_id AND a.attempt_no=1
    """
    # 即使没有任何输出，也要继续记录预期已到期的数量，截止后将缺失项交给对账。
    while time.monotonic() < deadline:
        before = time.monotonic()
        rows = cluster.Query(sql)
        after = time.monotonic()
        if after > deadline:
            break
        cost = round(1000 * (after - before), 3)
        completed = 0
        sent = 0
        waiting = Counter()
        # 只在首次读到执行和首条消息均已提交时登记调度延迟。
        for row in rows:
            now, execution, job, status, message, finished, shard = row.split("\t")
            now = float(now)
            if job == "NULL":
                continue
            if message != "NULL":
                observed.setdefault(int(execution), now)
            if message == "SENT":
                sent += 1
            if status == "SUCCESS" and finished == "1":
                completed += 1
            else:
                waiting[shard] += 1
        due = sum(1 for value in expected.values() if value <= now)
        samples.append({"at": now, "due": due, "scheduled": len(observed), "sent": sent,
                        "done": completed, "backlog": due - completed, "queryMs": cost, "queuedByShard": waiting})
        if progress:
            progress(dict(due=due, scheduled=len(observed), sent=sent, completed=completed, backlog=due-completed))
        if completed == sent == len(expected):
            break
        time.sleep(0.1)
    return samples, observed


def Results(cluster, expected, observed):
    """从计划向执行、消息、尝试、采集事件及打印日志逐层核对，保留异常明细。"""
    logs = cluster.Logs(min(expected.values()) // 1000 - 1)
    prints = Counter(re.findall(r"executionId=(\d+) attemptNo=(\d+) jobId=\d+ jobName=bench", logs))
    rows = cluster.Query(f"""
        SELECT JSON_OBJECT('job',j.job_id,'version',j.version,'due',UNIX_TIMESTAMP(e.scheduled_time)*1000,
            'id',e.execution_id,'status',e.status,'attempt',o.attempt_no,'message',o.message_id,
            'created',UNIX_TIMESTAMP(o.created_at)*1000,'sent',UNIX_TIMESTAMP(o.sent_at)*1000,
            'result',a.result,'finish',UNIX_TIMESTAMP(a.finished_at)*1000,
            'timeout',a.error_message LIKE '%超时%',
            'start',(SELECT MIN(UNIX_TIMESTAMP(observed_at)*1000) FROM benchmark_event
                     WHERE message_id=o.message_id AND execution_id=e.execution_id AND event_type='START'),
            'starts',(SELECT COUNT(*) FROM benchmark_event WHERE message_id=o.message_id
                      AND execution_id=e.execution_id AND event_type='START'),
            'publishes',(SELECT COUNT(*) FROM benchmark_event WHERE message_id=o.message_id
                         AND execution_id=e.execution_id AND event_type='PUBLISH'))
        FROM scheduler_job j LEFT JOIN job_execution e ON e.job_id=j.job_id
        LEFT JOIN job_outbox o ON o.execution_id=e.execution_id
        LEFT JOIN job_attempt a ON a.execution_id=e.execution_id AND a.attempt_no=o.attempt_no
        WHERE j.job_id BETWEEN {min(expected)} AND {max(expected)} ORDER BY j.job_id,e.execution_id,o.attempt_no
    """)
    result = []
    # 数据库时间均为 UTC 毫秒，业务日志只用于独立计数，不使用日志时钟计算延迟。
    for line in rows:
        row = json.loads(line)
        row["observed"] = observed.get(row["id"])
        row["prints"] = prints[(str(row["id"]), str(row["attempt"]))]
        result.append(row)
    return result


def RunRound(cluster, folder, count, seconds, timeout, progress=None):
    """执行一组固定输入，保存清单、采样、逐条结果和报告，发现对账问题时失败退出。"""
    folder.mkdir(parents=True)
    expected = Prepare(cluster, count, seconds, folder)
    samples, observed = Observe(cluster, expected, timeout, progress)
    Save(folder / "samples.json", samples)
    if not samples:
        raise TimeoutError(f"观察期限内没有返回采样结果 {folder}")
    rows = Results(cluster, expected, observed)
    Save(folder / "rows.json", rows)
    report = Analyze(expected, rows)
    CheckWindow(report, samples[-1], cluster.Query(orphanSql))
    report["oldestUnconfirmedMs"] = max(
        (samples[-1]["at"] - row["created"] for row in rows if row["created"] and row["sent"] is None),
        default=None)
    report["peakBacklog"] = max(item["backlog"] for item in samples)
    report["queryP95"] = Percentile([item["queryMs"] for item in samples], 95)
    report["sampleGapP95"] = Percentile([b["at"] - a["at"] for a, b in zip(samples, samples[1:])], 95)
    Save(folder / "summary.json", report)
    if progress:
        progress(dict(report, finalRound=True, sent=report["confirmed"], due=count,
                      backlog=count-report["completed"]))
    print(folder.name, "completed", report["completed"], "startP99", report["startP99"],
          "drainMs", report["drainMs"], "ok", report["ok"], flush=True)
    if not report["ok"]:
        raise RuntimeError(f"对账失败，查看 {folder}/summary.json")
    return report


def Emit(args, **event):
    if args.events:
        print("EVENT " + json.dumps(event), flush=True)


def Measure(args, delay, output):
    """为一个分发间隔建两个独立集群。轮流测量，单个时刻只给一组加压。"""
    phase = output / str(delay)
    clusters = [Cluster(n, delay, args.port + 2*(n-1), args.stop, args.no_build) for n in (1, 2)]

    def measure_one(cluster, iteration, shape, folder, seconds):
        def progress(sample):
            Emit(args, phase="RUNNING" if iteration else "WARMUP", interval=delay, round=iteration,
                 shape=shape, nodes=cluster.nodes, **sample)
        cluster.CheckStop()
        report = RunRound(cluster, folder, args.count, seconds, args.timeout, progress)
        if iteration:
            args.results.append(report)

    started = []
    try:
        # 两个集群从空卷开始，使用相同预热输入，预热不参与统计。
        for cluster in clusters:
            cluster.CheckStop()
            started.append(cluster)
            cluster.Start()
            measure_one(cluster, 0, "burst", phase / f"warmup-{cluster.nodes}", 1)
        # 每一轮颠倒实例数的测量顺序，分别施加均匀到期和同秒突发。
        for iteration in range(1, args.rounds + 1):
            # 同一批任务分别按给定时长分布或集中在一秒到期。
            for shape in shapes:
                seconds = args.seconds if shape == "uniform" else 1
                # 同一个时刻只给一个集群加压。
                for cluster in clusters:
                    folder = phase / RoundName(iteration, shape, cluster.nodes)
                    measure_one(cluster, iteration, shape, folder, seconds)
            clusters.reverse()
    finally:
        # 只回收本次随机命名的压测项目，保留宿主机原始数据和演示环境。
        failed = False
        for cluster in started:
            try:
                cluster.Close()
            except Exception:
                failed = True
        if failed:
            Emit(args, phase="CLEANUP_FAILED")
            raise RuntimeError("隔离环境回收失败")


def SourceRevision(folder):
    """仅在项目目录包含 Git 元数据时读取版本。解压版仍可按镜像编号核对。"""
    if not (folder / ".git").exists() or not shutil.which("git"):
        return None
    result = subprocess.run(["git", "rev-parse", "HEAD"], cwd=folder, stdin=subprocess.DEVNULL,
                            capture_output=True, text=True, timeout=10)
    return result.stdout.strip() if result.returncode == 0 else None


def Main():
    """解析实验规模，记录软件版本与固定参数，保存可复核的独立报告。"""
    parser = argparse.ArgumentParser()
    parser.add_argument("--rounds", type=int, default=5)
    parser.add_argument("--count", type=int, default=40)
    parser.add_argument("--seconds", type=int, default=4)
    parser.add_argument("--timeout", type=int, default=60)
    parser.add_argument("--port", type=int, default=18101)
    parser.add_argument("--intervals", type=int, nargs="+", default=[1000, 100])
    parser.add_argument("--output", type=Path, default=root / "target" / time.strftime("bench-%Y%m%d-%H%M%S"))
    parser.add_argument("--no-build", action="store_true")
    parser.add_argument("--events", action="store_true")
    args = parser.parse_args()
    args.stop = threading.Event() if args.events else None
    args.results = []
    if args.events:
        def watch():
            os.read(0, 1)
            args.stop.set()
        threading.Thread(target=watch, daemon=True).start()
    if min(args.rounds, args.count, args.seconds, *args.intervals) < 1 or args.timeout < args.seconds + 2:
        parser.error("轮次、负载、间隔需为正数，观察时间应覆盖整个到期窗口")
    args.output.mkdir(parents=True, exist_ok=False)
    if not args.no_build:
        Command(["docker", "compose", "build", "app-a"])
    image = os.environ.get("LITE_IMAGE", "litescheduler:local")
    environment = {"count": args.count, "seconds": args.seconds, "rounds": args.rounds,
                   "intervals": args.intervals, "samplingDelayMs": 100,
                   "git": SourceRevision(root),
                   "image": Command(["docker", "image", "inspect", image, "--format", "{{.Id}}"]),
                   "docker": Command(["docker", "info", "--format", "{{.ServerVersion}} {{.NCPU}} {{.MemTotal}}"]),
                   "java": Command(["docker", "run", "--rm", "--entrypoint", "java", image,
                                    "--version"])}
    Save(args.output / "environment.json", environment)
    Emit(args, phase="STARTING", environment=environment)
    if not args.events:
        print(args.output, flush=True)
    # 一档只改分发间隔，调度、消费、日志和 MySQL 参数保持一致。
    try:
        for delay in args.intervals:
            Measure(args, delay, args.output)
        if args.stop and args.stop.is_set():
            raise Cancelled()
    except Cancelled:
        Emit(args, phase="STOPPED")
        return
    WriteReport([args.output], args.output / "report.md")
    results = args.results
    summary = {key: statistics.median(r[key] for r in results)
               for key in ("completedPerSecond", "startP99", "drainMs")}
    Emit(args, phase="COMPLETED", ok=True, peakBacklog=max(r["peakBacklog"] for r in results),
         aggregation="正式轮次中位数，峰值积压取最大值", **summary)


if __name__ == "__main__":
    Main()
