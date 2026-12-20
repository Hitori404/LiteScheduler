"""独立演练选主接管、消息中断、重复投递、业务中断和持久化重启。"""

import argparse
import json
import time
from pathlib import Path

from cluster import Cluster, root
from smoke import Api


def WaitFor(cluster, sql, expected, timeout=75):
    """按独立数据库连接等待查询得到指定值，超时报告最后一次状态。"""
    started = time.monotonic()
    # 每次读取已提交结果，外层截止时间限定本次演练的观察范围。
    while time.monotonic() - started < timeout:
        result = cluster.Query(sql)
        if result == [str(expected)]:
            return round(time.monotonic() - started, 3)
        time.sleep(0.25)
    raise TimeoutError(f"{sql} expected {expected}, observed {result}")


def Plan(cluster, name):
    """创建指定名称的每日计划，初次触发时间由演练统一对齐。"""
    return Api(cluster.port, "/jobs", {"jobName": name, "cronExpression": "0 0 8 * * *"})["jobId"]


def Takeover(cluster):
    """停止当前 Leader，在其原有分片制造逾期任务，验证新任期和旧进程重启后的分配。"""
    port = cluster.port
    leader, term = cluster.Query("SELECT owner_id,term FROM leader_lease")[0].split("\t")
    nodeA = Api(port, "/ready")["nodeId"]
    service = "app-a" if nodeA == leader else "app-b"
    # 使用真实计划编号寻找目标节点持有的分片，不人工篡改分片归属。
    for number in range(50):
        job = Plan(cluster, f"takeover-{number}")
        owner, shard, epoch = cluster.Query(f"""
            SELECT s.owner_id,s.shard_id,s.epoch FROM scheduler_job j JOIN scheduler_shard s USING(shard_id)
            WHERE j.job_id={job}
        """)[0].split("\t")
        if owner == leader:
            break
    else:
        raise RuntimeError("没有找到 Leader 持有的分片")
    started = time.monotonic()
    cluster.Compose("kill", "-s", "SIGKILL", service)
    cluster.Query(f"UPDATE scheduler_job SET next_fire_time=UTC_TIMESTAMP() WHERE job_id={job}")
    WaitFor(cluster, f"SELECT term>{term} AND owner_id<>'{leader}' FROM leader_lease", 1)
    election = time.monotonic() - started
    WaitFor(cluster, f"SELECT epoch>{epoch} AND owner_id<>'{leader}' FROM scheduler_shard WHERE shard_id={shard}", 1)
    takeover = time.monotonic() - started
    WaitFor(cluster, f"SELECT COUNT(*) FROM job_execution WHERE job_id={job} AND status='SUCCESS'", 1)
    cluster.Compose("start", service)
    WaitFor(cluster, """SELECT COUNT(DISTINCT owner_id) FROM scheduler_shard
                        WHERE NOT handing_over AND lease_until>UTC_TIMESTAMP(6)""", 2)
    newPort = port if service == "app-a" else port + 1
    if Api(newPort, "/ready")["nodeId"] == leader:
        raise RuntimeError("重启复用了旧节点编号")
    WaitFor(cluster, f"SELECT COUNT(*) FROM job_execution WHERE job_id={job}", 1)
    return {"jobId": job, "shard": int(shard), "oldTerm": int(term),
            "newTerm": int(cluster.Query("SELECT term FROM leader_lease")[0]),
            "electionSeconds": round(election, 3), "takeoverSeconds": round(takeover, 3)}


def BrokerOutage(cluster):
    """停止 RabbitMQ，在断连窗口中验证暂停、改期和取消，恢复后核对同号重发。"""
    normal = Plan(cluster, "after-broker")
    cancel = Plan(cluster, "cancel")
    pause = Plan(cluster, "pause")
    changed = Plan(cluster, "changed")
    future = Plan(cluster, "future")
    cluster.Compose("stop", "rabbitmq")
    Api(cluster.port, f"/jobs/{pause}/pause", {"version": 0})
    cluster.Query(f"UPDATE scheduler_job SET next_fire_time=UTC_TIMESTAMP() WHERE job_id IN ({normal},{cancel},{pause})")
    Api(cluster.port, f"/jobs/{changed}", {"version": 0, "jobName": "later", "cronExpression": "0 0 9 * * *"}, "PUT")
    WaitFor(cluster, f"SELECT COUNT(*) FROM job_execution WHERE job_id IN ({normal},{cancel}) AND status='WAITING'", 2)
    WaitFor(cluster, "SELECT COUNT(*) FROM job_outbox WHERE failure_count>0 AND status<>'SENT'", 2)
    original = cluster.Query(f"""SELECT o.message_id,o.execution_id,o.attempt_no FROM job_outbox o JOIN job_execution e
                              USING(execution_id) WHERE e.job_id={normal}""")[0].split("\t")
    message, execution, attempt = original
    cancelId = cluster.Query(f"SELECT execution_id FROM job_execution WHERE job_id={cancel}")[0]
    Api(cluster.port + 1, f"/executions/{cancelId}/cancel", method="POST")
    cluster.Compose("start", "rabbitmq")
    started = time.monotonic()
    WaitFor(cluster, "SELECT COUNT(*) FROM job_outbox WHERE status<>'SENT'", 0)
    WaitFor(cluster, f"SELECT status FROM job_execution WHERE execution_id={execution}", "SUCCESS")
    ackCount = f"""SELECT COUNT(*) FROM benchmark_event WHERE message_id={message}
                   AND event_type IN ('ACK','REDELIVERED_ACK')"""
    WaitFor(cluster, ackCount, 1)
    drain = time.monotonic() - started
    WaitFor(cluster, f"""SELECT COUNT(*) FROM job_outbox WHERE message_id={message} AND execution_id={execution}
                         AND attempt_no={attempt} AND status='SENT'""", 1)
    # 模拟确认写回丢失后的原消息重发，两个消费者都必须按已提交状态去重。
    cluster.Query(f"UPDATE job_outbox SET status='PENDING',sent_at=NULL WHERE message_id={message}")
    WaitFor(cluster, f"SELECT status FROM job_outbox WHERE message_id={message}", "SENT")
    WaitFor(cluster, ackCount, 2)
    WaitFor(cluster, f"SELECT COUNT(*) FROM job_execution WHERE job_id IN ({pause},{changed},{future})", 0)
    WaitFor(cluster, f"SELECT status FROM job_execution WHERE execution_id={cancelId}", "CANCELLED")
    WaitFor(cluster, f"SELECT COUNT(*) FROM job_attempt WHERE execution_id={cancelId}", 0)
    WaitFor(cluster, f"SELECT COUNT(*) FROM benchmark_event WHERE execution_id={execution} AND event_type='START'", 1)
    publishes = int(cluster.Query(f"SELECT COUNT(*) FROM benchmark_event WHERE message_id={message} AND event_type='PUBLISH'")[0])
    if publishes < 2:
        raise RuntimeError("未观察到原编号重发")
    return {"messageId": int(message), "executionId": int(execution), "attempt": int(attempt),
            "publishCalls": publishes, "acks": 2, "starts": 1, "cancelled": int(cancelId), "drainSeconds": round(drain, 3)}


def WorkerLoss(cluster):
    """压测库内暂时阻塞首次结果写回，在业务打印后强停进程，检查数据库恢复。"""
    job = Plan(cluster, "worker-loss")
    # 触发器仅建立在当前随机项目内，命名锁只拦截第 1 次成功写回。
    cluster.Query("SELECT GET_LOCK('lite_hold_finish',1)")
    cluster.Query("""CREATE TRIGGER hold_first_finish BEFORE UPDATE ON job_attempt FOR EACH ROW
                     DO IF(NEW.attempt_no=1 AND NEW.result='SUCCESS',GET_LOCK('lite_hold_finish',40),0)""")
    try:
        cluster.Query(f"UPDATE scheduler_job SET next_fire_time=UTC_TIMESTAMP() WHERE job_id={job}")
        WaitFor(cluster, """SELECT COUNT(*) FROM performance_schema.metadata_locks
                            WHERE OBJECT_NAME='lite_hold_finish' AND LOCK_STATUS='PENDING'""", 1, 25)
        execution = cluster.Query(f"SELECT execution_id FROM job_execution WHERE job_id={job} AND status='RUNNING'")[0]
        cluster.Compose("kill", "-s", "SIGKILL", "app-a", "app-b")
    finally:
        cluster.Query("SELECT RELEASE_LOCK('lite_hold_finish')")
        cluster.Query("DROP TRIGGER hold_first_finish")
    cluster.Compose("start", "app-a", "app-b")
    recovery = WaitFor(cluster, f"SELECT status FROM job_execution WHERE execution_id={execution}", "SUCCESS", 90)
    results = cluster.Query(f"SELECT attempt_no,result FROM job_attempt WHERE execution_id={execution} ORDER BY attempt_no")
    if results != ["1\tFAILED", "2\tSUCCESS"]:
        raise RuntimeError(f"执行器退出后尝试历史异常 {results}")
    WaitFor(cluster, f"SELECT COUNT(*) FROM job_outbox WHERE execution_id={execution}", 2)
    return {"executionId": int(execution), "recoverySeconds": recovery, "attempts": results}


def AckLoss(cluster):
    """持有演练专用命名锁，在提交成功、手动确认之前中止消费者，核对真实重投。"""
    job = Plan(cluster, "ack-loss")
    cluster.Query("SELECT GET_LOCK('lite_hold_ack',1)")
    try:
        cluster.Query(f"UPDATE scheduler_job SET next_fire_time=UTC_TIMESTAMP() WHERE job_id={job}")
        WaitFor(cluster, f"SELECT COUNT(*) FROM job_execution WHERE job_id={job} AND status='SUCCESS'", 1)
        execution = cluster.Query(f"SELECT execution_id FROM job_execution WHERE job_id={job}")[0]
        WaitFor(cluster, f"""SELECT COUNT(*) FROM benchmark_event WHERE execution_id={execution}
                         AND event_type='ACK_WAIT'""", 1, 8)
        WaitFor(cluster, f"SELECT status FROM job_outbox WHERE execution_id={execution}", "SENT", 8)
        cluster.Compose("kill", "-s", "SIGKILL", "app-a", "app-b")
    finally:
        cluster.Query("SELECT RELEASE_LOCK('lite_hold_ack')")
    cluster.Compose("start", "app-a", "app-b")
    WaitFor(cluster, f"""SELECT COUNT(*) FROM benchmark_event WHERE execution_id={execution}
                     AND event_type='REDELIVERED_ACK'""", 1)
    WaitFor(cluster, f"SELECT COUNT(*) FROM benchmark_event WHERE execution_id={execution} AND event_type='START'", 1)
    WaitFor(cluster, f"SELECT COUNT(*) FROM job_attempt WHERE execution_id={execution}", 1)
    return {"executionId": int(execution), "redeliveredAndAcked": True, "starts": 1}


def Restart(cluster):
    """整组重启并重新执行初始化，确认历史记录和授权任期未被清空。"""
    sql = """SELECT COUNT(*),COALESCE(MAX(execution_id),0),SUM(status='SUCCESS') FROM job_execution"""
    before = cluster.Query(sql)
    term = int(cluster.Query("SELECT term FROM leader_lease")[0])
    cluster.Disconnect()
    cluster.Compose("down")
    cluster.Start()
    if cluster.Query(sql) != before or int(cluster.Query("SELECT term FROM leader_lease")[0]) < term:
        raise RuntimeError("整组重启后历史或任期不匹配")
    return {"historyPreserved": True, "executions": int(before[0].split("\t")[0])}


def SaveStep(output, report, name, result):
    """将本项名称和实测结果追加到指定报告，后续步骤失败也能保留诊断数据。"""
    report[name] = result
    print(name, result, flush=True)
    output.write_text(json.dumps(report, indent=2), encoding="utf-8")


def Main():
    """创建独立故障演练集群，逐项保存实测记录，退出时删除本次临时项目。"""
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18201)
    parser.add_argument("--output", type=Path, default=root / "target" / "faults.json")
    args = parser.parse_args()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    cluster = Cluster(2, 1000, args.port)
    cluster.env["LITE_VERIFY_ACK"] = "true"
    report = {}
    try:
        cluster.Start()
        SaveStep(args.output, report, "Takeover", Takeover(cluster))
        SaveStep(args.output, report, "BrokerOutage", BrokerOutage(cluster))
        SaveStep(args.output, report, "WorkerLoss", WorkerLoss(cluster))
        SaveStep(args.output, report, "AckLoss", AckLoss(cluster))
        SaveStep(args.output, report, "Restart", Restart(cluster))
    finally:
        cluster.Close()


if __name__ == "__main__":
    Main()
