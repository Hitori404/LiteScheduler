"""Console's Compose contract can be verified without touching running services."""

import json
import os
import subprocess
import unittest
import uuid
from pathlib import Path


class ConsoleTests(unittest.TestCase):
    def test_runner_rules_are_linux_text_on_windows_checkouts(self):
        # nft rejects CRLF even in an otherwise valid ruleset.
        rules = Path(__file__).with_name("runner") / "egress.nft"
        self.assertNotIn(b"\r", rules.read_bytes())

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
            shared = f"runner-{letter}"
            self.assertEqual({v["source"] for v in app["volumes"]},
                             {"db-client", "mq-client", "program-client", shared, f"stage-{letter}"})
            self.assertTrue(next(v["read_only"] for v in app["volumes"] if v["source"] == shared))
            runner = services[shared]
            self.assertEqual({v["source"] for v in runner["volumes"]}, {shared, f"stage-{letter}"})
            self.assertEqual(set(runner["networks"]), {"egress"})
            self.assertNotIn("ports", runner)
            self.assertTrue(runner["read_only"])
            self.assertGreater(int(runner["pids_limit"]), 0)
            self.assertGreater(float(runner["cpus"]), 0)
            self.assertGreater(int(runner["mem_limit"]), 0)
            self.assertEqual(app["environment"]["LITESCHEDULER_PROGRAMS_RUNNER"], "/run/lite/runner.sock")
            self.assertIn(shared, app["depends_on"])
            self.assertNotIn("program-s3", app["depends_on"])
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
                self.assertIn(b"denied" if denied is True else denied, result.stderr)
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
                ALTER TABLE scheduler_job DROP INDEX idx_job_resource, DROP last_edit_version, DROP resource_id, DROP program_arguments,
                    DROP timeout_seconds, DROP max_attempts;
                ALTER TABLE job_execution DROP CHECK chk_program_claim, DROP CHECK chk_execution_source;
                ALTER TABLE job_execution DROP INDEX uk_job_execution_manual, DROP manual_request_id, DROP program_claim,
                    DROP resource_id, DROP program_arguments, DROP timeout_seconds, DROP max_attempts,
                    MODIFY scheduled_time DATETIME NOT NULL;
                ALTER TABLE job_attempt DROP node_id, DROP started_at, DROP ended_at, DROP exit_code;
                INSERT INTO scheduler_job(job_id,job_name,cron_expression,next_fire_time,shard_id)
                    VALUES (77,'legacy','0 * * * * *',UTC_TIMESTAMP(),MOD(CRC32('77'),16));
                INSERT INTO job_execution(job_id,job_name,scheduled_time,status,current_attempt,shard_id,created_at)
                    SELECT job_id,job_name,next_fire_time,'SUCCESS',1,shard_id,UTC_TIMESTAMP() FROM scheduler_job;
                INSERT INTO job_attempt(execution_id,attempt_no,shard_id,executor_id,delivery_token,
                    claimed_at,lease_until,max_run_until,finished_at,result)
                    SELECT execution_id,1,shard_id,UUID(),UUID(),created_at,created_at,created_at,created_at,'SUCCESS'
                    FROM job_execution;
                UPDATE leader_lease SET term=43 WHERE lease_id=1;
                INSERT INTO benchmark_batch (batch_id,registered,cron_expression,first_fire_time,started_at)
                VALUES ('before-upgrade',1,'0 * * * * *',UTC_TIMESTAMP(),UTC_TIMESTAMP());""")
            query("root", "db-admin/password", b"DROP INDEX idx_scheduler_job_due ON scheduler_job;")
            failed = subprocess.run([*compose, *init, "db-init"], cwd=root, capture_output=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertIn(b"schema mismatch", failed.stderr)
            self.assertEqual(query("root", "db-admin/password", b"""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name IN ('scheduler_job','job_attempt','job_execution')
                AND column_name IN ('resource_id','exit_code','manual_request_id');
                """), b"0")
            query("root", "db-admin/password", b"""
                CREATE INDEX idx_scheduler_job_due ON scheduler_job (shard_id,enabled,next_fire_time,job_id);
                ALTER TABLE job_execution MODIFY scheduled_time DATETIME(6) NOT NULL;
                """)
            # Unexpected precision must not be silently truncated when making the column nullable.
            invalid = subprocess.run([*compose, *init, "db-init"], cwd=root, capture_output=True)
            self.assertNotEqual(invalid.returncode, 0)
            self.assertIn(b"schema mismatch", invalid.stderr)
            self.assertEqual(query("root", "db-admin/password", b"""
                SELECT column_type FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name='job_execution' AND column_name='scheduled_time';
                """), b"datetime(6)")
            query("root", "db-admin/password", b"""
                ALTER TABLE job_execution MODIFY scheduled_time DATETIME NOT NULL;
                """)
            run(*init, "db-init")
            self.assertEqual(query(*admin, b"SELECT term FROM leader_lease;"), b"43")
            self.assertEqual(query(*admin, b"SELECT batch_id FROM benchmark_batch;"), b"before-upgrade")
            self.assertEqual(query(*admin, b"""
                SELECT j.max_attempts,e.max_attempts,e.scheduled_time IS NOT NULL,e.resource_id IS NULL,
                       a.exit_code IS NULL,a.result FROM scheduler_job j JOIN job_execution e USING(job_id)
                       JOIN job_attempt a USING(execution_id) WHERE job_id=77;
                """), b"3\t3\t1\t1\t1\tSUCCESS")
            query(*core, b"""INSERT INTO program_resource
                (request_id,file_name,entry_point,size_bytes,sha256,bucket,object_key,created_at)
                VALUES (UUID(),'a.py','a.py',4,SHA2('pass',256),'test','test',UTC_TIMESTAMP());
                UPDATE program_resource SET status='READY',verification_version=verification_version+1;""")
            run(*init, "db-init")
            self.assertEqual(query(*admin, b"SELECT status FROM program_resource;"), b"READY")
            query(*core, b"""
                INSERT INTO job_execution(job_id,job_name,scheduled_time,status,current_attempt,shard_id,created_at,
                    resource_id,program_arguments,timeout_seconds,max_attempts)
                VALUES (77,'program',UTC_TIMESTAMP()+INTERVAL 1 DAY,'WAITING',1,MOD(CRC32('77'),16),UTC_TIMESTAMP(),
                    1,'[]',300,1);""")
            query(*core, b"UPDATE job_execution SET status='RUNNING' WHERE status='WAITING';",
                  denied=b"chk_program_claim")
            self.assertEqual(query(*admin, b"SELECT status FROM job_execution WHERE resource_id=1;"), b"WAITING")
            query(*admin, b"UPDATE job_execution SET status='SUCCESS';", denied=True)
            query(*admin, b"SELECT object_key FROM program_resource;", denied=True)
            query(*admin, b"SELECT sha256 FROM program_resource;", denied=True)
            query(*admin, b"SELECT preview, expires_at FROM attempt_file;")
            query(*admin, b"SELECT object_key FROM attempt_file;", denied=True)
            query(*admin, b"SELECT volume_id FROM attempt_output;", denied=True)
            query(*core, b"UPDATE attempt_output SET volume_lost=TRUE;", denied=True)
            query(*admin, b"UPDATE program_resource SET status='FAILED';", denied=True)
            query(*core, b"UPDATE program_resource SET object_key='changed';", denied=True)
            query(*core, b"UPDATE program_resource SET request_id=UUID();", denied=True)
            query(*core, b"DELETE FROM program_resource;", denied=True)
        finally:
            run("down", "-v")
