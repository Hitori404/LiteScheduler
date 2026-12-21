"""Console's Compose contract can be verified without touching running services."""

import json
import subprocess
import unittest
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
        services = config("--profile", "extra")["services"]
        self.assertNotIn("ports", services["rabbitmq"])
        mysql_port, = services["mysql"]["ports"]
        self.assertEqual((mysql_port["host_ip"], int(mysql_port["published"])), ("127.0.0.1", 13306))
        for index, letter in enumerate("abcde", 1):
            app = services["app-" + letter]
            port, = app["ports"]
            self.assertEqual((port["host_ip"], int(port["published"])), ("127.0.0.1", 8080 + index))
            self.assertEqual(app["image"], "liteconsolecheck:console")
            self.assertEqual(app["environment"]["LITESCHEDULER_CONSOLE_ENABLED"], "true")
            self.assertEqual({v["source"] for v in app["volumes"]}, {"db-client", "mq-client"})
        self.assertEqual(services["db-init"]["environment"]["LITE_CONSOLE"], "true")
