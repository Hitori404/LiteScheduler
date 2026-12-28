"""Console's Compose contract can be verified without touching running services."""

import json
import os
import subprocess
import unittest
import uuid
from pathlib import Path


class ConsoleTests(unittest.TestCase):
    def test_console_is_loopback_only_and_expands_on_demand(self):
        base = ["docker", "compose", "-p", "liteconsolecheck", "-f", "compose.yaml",
                "-f", "compose.console.yaml"]

        def config(*args):
            return json.loads(subprocess.check_output(
                [*base, *args, "config", "--format", "json"], cwd=Path(__file__).resolve().parents[1]))

        defaults = config()["services"]
        self.assertEqual({s for s in defaults if s.startswith("app-")}, {"app-a", "app-b"})
        expanded = config("--profile", "extra")
        services = expanded["services"]
        store = services["seaweedfs"]
        s3 = services["program-s3"]
        for service in (store, s3):
            self.assertNotIn("ports", service)
            self.assertNotIn("AWS_SECRET_ACCESS_KEY", service.get("environment", {}))
        self.assertIn("-ip.bind=127.0.0.1", store["command"])
        self.assertIn("-bucket=lite-programs,lite-logs,lite-artifacts", store["command"])
        self.assertEqual(s3["network_mode"], "service:seaweedfs")
        self.assertIn("-config=/run/program-store/s3.json", s3["command"])
        self.assertIn("-iam=false", s3["command"])
        self.assertTrue(expanded["networks"]["storage"]["internal"])
        self.assertNotIn("ports", services["rabbitmq"])
        mysql_port, = services["mysql"]["ports"]
        self.assertEqual((mysql_port["host_ip"], int(mysql_port["published"])), ("127.0.0.1", 13306))
        for index, letter in enumerate("abcde", 1):
            app = services["app-" + letter]
            port, = app["ports"]
            self.assertEqual((port["host_ip"], int(port["published"])), ("127.0.0.1", 8080 + index))
            self.assertEqual(app["image"], "liteconsolecheck:console")
            self.assertEqual(app["environment"]["LITESCHEDULER_CONSOLE_ENABLED"], "true")
            self.assertEqual({v["source"] for v in app["volumes"]}, {"db-client", "mq-client", "program-client"})
            self.assertIn("storage", app["networks"])
            self.assertEqual(app["environment"]["LITESCHEDULER_PROGRAMS_ENDPOINT"], "http://seaweedfs:8333")
            self.assertTrue(next(v["read_only"] for v in app["volumes"] if v["source"] == "program-client"))
        self.assertEqual(services["db-init"]["environment"]["LITE_CONSOLE"], "true")

    @unittest.skipUnless(os.getenv("LITE_COMPOSE_IT") == "1", "仅在独立测试卷验证存量库升级")
    def test_upgrade_keeps_leases_and_limits_access_to_programs(self):
        root = Path(__file__).resolve().parents[1]
        compose = ["docker", "compose", "-p", "liteprogram" + uuid.uuid4().hex[:10],
                   "-f", "compose.yaml", "-f", "compose.console.yaml"]

        def run(*args, sql=None, denied=False):
            result = subprocess.run([*compose, *args], cwd=root, input=sql, capture_output=True)
            if denied:
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(b"denied", result.stderr)
            else:
                result.check_returncode()
            return result.stdout.strip()

        def query(user, password, sql, denied=False):
            return run("run", "--rm", "--no-deps", "-T", "--entrypoint", "/bin/bash", "credentials", "-ec",
                       f'MYSQL_PWD=$(cat /run/{password}) mysql -hmysql -u{user} -N lite_scheduler',
                       sql=sql, denied=denied)

        init = ["run", "--rm", "--no-deps", "-T"]
        admin = ("console_reader", "admin-client/password")
        core = ("scheduler", "db-client/spring.datasource.password")
        try:
            run("up", "-d", "--wait", "--wait-timeout", "120", "mysql")
            run(*init, "-e", "LITE_CONSOLE=false", "db-init")
            query("root", "db-admin/password", (root / "deploy" / "batches.sql").read_bytes())
            query("root", "db-admin/password", b"""
                UPDATE leader_lease SET term=43 WHERE lease_id=1;
                INSERT INTO benchmark_batch (batch_id,registered,cron_expression,first_fire_time,started_at)
                VALUES ('before-upgrade',1,'0 * * * * *',UTC_TIMESTAMP(),UTC_TIMESTAMP());""")
            run(*init, "db-init")
            self.assertEqual(query(*admin, b"SELECT term FROM leader_lease;"), b"43")
            self.assertEqual(query(*admin, b"SELECT batch_id FROM benchmark_batch;"), b"before-upgrade")
            query(*core, b"""INSERT INTO program_resource
                (request_id,file_name,entry_point,size_bytes,sha256,bucket,object_key,created_at)
                VALUES (UUID(),'a.py','a.py',4,SHA2('pass',256),'test','test',UTC_TIMESTAMP());
                UPDATE program_resource SET status='READY',verification_version=verification_version+1;""")
            run(*init, "db-init")
            self.assertEqual(query(*admin, b"SELECT status FROM program_resource;"), b"READY")
            query(*admin, b"SELECT object_key FROM program_resource;", denied=True)
            query(*admin, b"SELECT sha256 FROM program_resource;", denied=True)
            query(*admin, b"UPDATE program_resource SET status='FAILED';", denied=True)
            query(*core, b"UPDATE program_resource SET object_key='changed';", denied=True)
            query(*core, b"UPDATE program_resource SET request_id=UUID();", denied=True)
            query(*core, b"DELETE FROM program_resource;", denied=True)
        finally:
            run("down", "-v")
