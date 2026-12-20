"""检查 compose 的部署合同，真正启动服务的用例只在指定开关下运行。"""

import json
import os
import subprocess
import unittest
import uuid
from pathlib import Path

from benchmark import orphanSql

root = Path(__file__).resolve().parents[1]


class DeploymentTests(unittest.TestCase):
    """验证最终 Compose 配置和隔离数据库的初始化行为。"""

    def test_LocalPair(self):
        """两进程共享镜像和内部依赖，宿主机仅通过回环地址访问 API。"""
        config = subprocess.check_output(["docker", "compose", "config", "--format", "json"], cwd=root,
                                         env=dict(os.environ, LITE_PORT_A="8081", LITE_PORT_B="8082"))
        services = json.loads(config)["services"]
        self.assertEqual(services["app-a"]["image"], services["app-b"]["image"])
        # 分别校验两个入口都等待初始化完成。
        for name, port in [("app-a", 8081), ("app-b", 8082)]:
            app = services[name]
            self.assertEqual(app["ports"][0]["host_ip"], "127.0.0.1")
            self.assertEqual(int(app["ports"][0]["published"]), port)
            self.assertEqual(app["depends_on"]["db-init"]["condition"], "service_completed_successfully")
            self.assertEqual(app["depends_on"]["rabbitmq"]["condition"], "service_healthy")
            self.assertIn("healthcheck", app)
        self.assertNotIn("ports", services["mysql"])
        self.assertNotIn("ports", services["rabbitmq"])

    @unittest.skipUnless(os.getenv("LITE_COMPOSE_IT") == "1", "需要独立 Docker 测试卷")
    def test_InitPreservesExistingLeasesAndRejectsDrift(self):
        """在新项目中复用一次卷，验证重复建表保留任期，索引不匹配则停止，不修写旧表。"""
        compose = ["docker", "compose", "-p", "litecheck" + uuid.uuid4().hex[:10]]
        mysql = compose + ["exec", "-T", "mysql", "sh", "-c",
                           'MYSQL_PWD=$(cat /run/db-admin/password) mysql -uroot -N "$MYSQL_DATABASE"']
        init = compose + ["run", "--rm", "--no-deps", "db-init"]
        try:
            subprocess.run(compose + ["up", "-d", "--wait", "--wait-timeout", "120", "mysql"],
                           cwd=root, check=True)
            subprocess.run(init, cwd=root, check=True)
            subprocess.run(mysql, input=b"UPDATE leader_lease SET term=43 WHERE lease_id=1;", cwd=root, check=True)
            subprocess.run(init, cwd=root, check=True)
            term = subprocess.check_output(mysql, input=b"SELECT term FROM leader_lease;", cwd=root)
            self.assertEqual(term.strip(), b"43")
            probe = (root / "deploy" / "measure.sql").read_text(encoding="utf-8")
            probe += """\nINSERT INTO job_outbox(message_id,execution_id,attempt_no,status,created_at)
                       VALUES(82,901,1,'PENDING',UTC_TIMESTAMP());\n"""
            orphans = subprocess.check_output(mysql, input=(probe + orphanSql).encode(), cwd=root)
            self.assertEqual(orphans.strip(), b"message:82")
            subprocess.run(mysql, input=b"DROP TABLE benchmark_event;", cwd=root, check=True)
            subprocess.run(init, cwd=root, check=True)
            subprocess.run(mysql, input=b"DROP INDEX idx_scheduler_job_due ON scheduler_job;", cwd=root, check=True)
            rejected = subprocess.run(init, cwd=root, capture_output=True)
            self.assertNotEqual(rejected.returncode, 0)
            self.assertIn(b"schema mismatch", rejected.stderr + rejected.stdout)
            term = subprocess.check_output(mysql, input=b"SELECT term FROM leader_lease;", cwd=root)
            self.assertEqual(term.strip(), b"43")
        finally:
            subprocess.run(compose + ["down", "-v"], cwd=root, check=True)
