"""在独立 Compose 项目中运行压测，不连接演示库或宿主机 MySQL。"""

import os
import subprocess
import time
import uuid
from pathlib import Path

from smoke import Api

root = Path(__file__).resolve().parents[1]


class Cancelled(Exception):
    """主机请求结束本次独立实验。"""


def Command(args, **kwargs):
    """在项目根目录运行命令，返回 UTF-8 输出，任何非零状态都使本轮失败。"""
    # 控制管道只供压测脚本使用，工具进程不得继承或读取它。
    return subprocess.check_output(args, cwd=root, stdin=subprocess.DEVNULL,
                                   text=True, encoding="utf-8", timeout=600, **kwargs).strip()


class Cluster:
    """每组实例使用新项目、独立卷、隔离虚拟主机和一条独立 MySQL 采样连接。"""

    def __init__(self, nodes, delay, basePort, stop=None, no_build=False):
        """设置实例数、分发间隔和两个本机 API 端口，项目名由本次运行生成。"""
        self.nodes = nodes
        self.stop = stop
        self.no_build = no_build
        self.port = basePort
        self.name = "litebench" + uuid.uuid4().hex[:12]
        self.env = dict(os.environ, LITE_DB="lite_bench", LITE_VHOST="lite-bench",
                        LITE_MEASURE="true", LITE_PORT_A=str(basePort), LITE_PORT_B=str(basePort + 1),
                        LITE_DISPATCH_MS=str(delay))
        self.services = ["app-a", "app-b"][:nodes]
        self.connection = None
        self.apps = []

    def Compose(self, *args):
        """只在本对象创建的项目中运行指定子命令。"""
        cmd = ["docker", "compose", "-p", self.name, "-f", "compose.yaml", *args]
        if self.stop is None or args[0] != "up":
            return Command(cmd, env=self.env)
        with subprocess.Popen(cmd, cwd=root, env=self.env, stdin=subprocess.DEVNULL) as process:
            while process.poll() is None:
                if self.stop.wait(0.25):
                    # The Compose CLI is a Docker child process on Windows.
                    if os.name == "nt":
                        subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"],
                                       stdin=subprocess.DEVNULL, timeout=10)
                    else:
                        process.terminate()
                    raise Cancelled()
            if process.returncode:
                raise RuntimeError("隔离环境启动失败")

    def CheckStop(self):
        if self.stop is not None and self.stop.is_set():
            raise Cancelled()

    def Start(self):
        """等待依赖、应用健康和均衡分配，再打开可重复采样的连接。"""
        print("Starting", self.name, self.nodes, flush=True)
        self.apps.clear()
        self.CheckStop()
        build = ["--no-build"] if self.no_build else []
        self.Compose("up", "-d", "--wait", "--wait-timeout", "150", *build, *self.services)
        self.CheckStop()
        mysql = self.Compose("ps", "-q", "mysql")
        self.connection = subprocess.Popen(
            ["docker", "exec", "-i", mysql, "bash", "-ec",
             'test "$MYSQL_DATABASE" = lite_bench && export MYSQL_PWD=$(cat /run/db-admin/password) && '
             'exec mysql -uroot --default-character-set=utf8mb4 -BN --raw --unbuffered lite_bench'],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8")
        self.Query("SET time_zone = '+00:00'")
        # 以 API 返回的实际节点身份确认每个应用分到了预期数量的有效分片。
        for i, service in enumerate(self.services):
            self.apps.append(self.Compose("ps", "-q", service))
            node = Api(self.port + i, "/ready")["nodeId"]
            deadline = time.monotonic() + 60
            # 节点加入时分片可能还在交接，等到重新授权后再开始预热。
            while time.monotonic() < deadline:
                owned = self.Query(f"""SELECT COUNT(*) FROM scheduler_shard WHERE owner_id='{node}'
                                    AND NOT handing_over AND lease_until>UTC_TIMESTAMP(6)""")
                if int(owned[0]) == 16 // self.nodes:
                    break
                time.sleep(0.5)
            else:
                raise TimeoutError("分片未完成分配")

    def Query(self, sql):
        """通过独立连接执行一段内部 SQL，读到结束标记后返回每行文本。"""
        self.CheckStop()
        process = self.connection
        process.stdin.write(sql.strip().rstrip(";") + ";\nSELECT 'LITE_QUERY_END';\n")
        process.stdin.flush()
        lines = []
        # 每次只读当前请求的结果，保留同一事务和会话变量。
        for line in process.stdout:
            if line.strip() == "LITE_QUERY_END":
                return lines
            lines.append(line.rstrip("\r\n"))
        raise RuntimeError("独立 MySQL 观察连接已关闭")

    def Logs(self, since):
        """读取给定 UTC 秒数以来本轮应用的业务输出，核对数据库采样事件。"""
        logs = []
        # 合并两个执行器的输出，所有日志仍保留各自的执行和尝试编号。
        for app in self.apps:
            logs.append(Command(["docker", "logs", "--since", str(since), app], stderr=subprocess.STDOUT))
        return "\n".join(logs)

    def Disconnect(self):
        """关闭独立采样连接，允许重新启动同一个项目。"""
        if self.connection:
            self.connection.stdin.close()
            self.connection.wait(timeout=10)
            self.connection.stdout.close()
            self.connection = None

    def Close(self):
        """关闭采样连接并仅清理本对象创建的临时项目和卷。"""
        try:
            self.Disconnect()
        finally:
            self.Compose("down", "-v")
