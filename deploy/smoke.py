"""从演示实例 A 创建每分钟计划，从 B 验证首次成功，最后暂停该计划。"""

import json
import sys
import time
import uuid
from urllib.request import Request, urlopen


def Api(port, path, data=None, method=None):
    """向指定本机端口和路径发送可选 JSON，返回解析的响应。"""
    body = None if data is None else json.dumps(data).encode()
    request = Request(f"http://127.0.0.1:{port}{path}", data=body, method=method,
                      headers={"Content-Type": "application/json"})
    with urlopen(request, timeout=6) as response:
        return json.load(response)


def Smoke(portA, portB):
    """通过两个入口验证节点身份、首次执行、业务结果和版本变更。"""
    if Api(portA, "/ready")["nodeId"] == Api(portB, "/ready")["nodeId"]:
        raise RuntimeError("两个入口指向同一进程")
    plan = Api(portA, "/jobs", {"jobName": "smoke-" + uuid.uuid4().hex, "cronExpression": "0 * * * * *"})
    path = "/jobs/" + str(plan["jobId"])
    try:
        deadline = time.monotonic() + 95
        # 跨过下一个整分钟，等待调度、发布及消费提交。
        while time.monotonic() < deadline:
            history = Api(portB, path + "/executions")
            if history and history[0]["status"] == "SUCCESS":
                detail = Api(portB, "/executions/" + str(history[0]["executionId"]))
                if (len(history) != 1 or detail["scheduledTime"] != plan["nextFireTime"]
                        or len(detail["attempts"]) != 1 or detail["attempts"][0]["result"] != "SUCCESS"):
                    raise RuntimeError(detail)
                print(json.dumps(detail, ensure_ascii=False))
                return
            time.sleep(1)
        raise TimeoutError("首次执行未在 95 秒内完成")
    finally:
        Api(portA, path + "/pause", {"version": Api(portA, path)["version"]})


if __name__ == "__main__":
    if len(sys.argv) == 3:
        Smoke(int(sys.argv[1]), int(sys.argv[2]))
    else:
        Smoke(8081, 8082)
