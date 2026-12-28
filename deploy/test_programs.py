"""仅在专用双实例集群验证上传、对象内容和实际字节边界。"""

import concurrent.futures
import hashlib
import http.client
import json
import os
import subprocess
import unittest
import uuid
from pathlib import Path
from urllib.parse import urlencode

root = Path(__file__).resolve().parents[1]


def container(service, *args, sql=None):
    return subprocess.check_output(
        ["docker", "compose", "-p", "litescheduler-it", "-f", "compose.yaml", "-f", "compose.console.yaml",
         "exec", "-T", service, *args], cwd=root, input=sql).strip()


def admin(path, body=None):
    client = http.client.HTTPConnection("127.0.0.1", 8090, timeout=200)
    try:
        if body is None:
            client.request("GET", path)
        else:
            client.request("POST", path, body, {"Content-Type": "application/octet-stream"}, encode_chunked=True)
        response = client.getresponse()
        return response.status, json.loads(response.read())
    finally:
        client.close()


@unittest.skipUnless(os.getenv("LITESCHEDULER_LIVE") == "litescheduler-it", "仅在专用测试项目运行")
class ProgramTests(unittest.TestCase):
    def setUp(self):
        code, info = admin("/api/admin/ready")
        self.assertEqual(code, 200)
        self.assertTrue(info["testProject"])

    def verify_object(self, request_id, resource, expected_hash):
        sql = f"""SELECT resource_id, bucket, object_key, size_bytes, sha256, status FROM program_resource
                  WHERE request_id='{request_id}';""".encode()
        rows = container("mysql", "sh", "-ec",
                         'MYSQL_PWD=$(cat /run/db-admin/password) mysql -uroot -N lite_scheduler', sql=sql)
        self.assertEqual(len(rows.splitlines()), 1)
        number, bucket, key, size, checksum, status = rows.decode().split("\t")
        self.assertEqual((number, bucket, int(size), checksum, status),
                         (resource["resourceId"], "lite-programs", resource["sizeBytes"], expected_hash, "READY"))
        self.assertRegex(key, r"^scripts/[a-f0-9-]{36}$")
        path = bucket + "/" + key
        digest = container("seaweedfs", "sh", "-ec",
                           'curl -fsS "http://127.0.0.1:8888/buckets/$1" | sha256sum', "verify", path)
        self.assertEqual(digest.split()[0].decode(), expected_hash)
        denied = container("app-a", "curl", "-sS", "-o", "/dev/null", "-w", "%{http_code}",
                           "http://seaweedfs:8333/" + path)
        self.assertEqual(denied, b"403")
        container("app-a", "sh", "-ec",
                  '! curl -s --max-time 3 -o /dev/null "http://seaweedfs:8888/buckets/$1"', "verify", path)
        return key

    def test_concurrent_replay_and_conflict(self):
        request_id = uuid.uuid4()
        script = b"print('test')\n"
        url = "/api/resources?" + urlencode({"fileName": "日报.py", "requestId": request_id})
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
            results = list(pool.map(lambda _: admin(url, script), range(6)))
        code, saved = results[0]
        self.assertEqual(code, 200)
        self.assertEqual(saved["status"], "READY")
        self.assertEqual(results, [results[0]] * 6)
        self.assertEqual(admin(url, b"print('else')\n")[0], 409)
        checksum = hashlib.sha256(script).hexdigest()
        first_key = self.verify_object(request_id, saved, checksum)

        new_id = uuid.uuid4()
        code, other = admin("/api/resources?" + urlencode({"fileName": "日报.py", "requestId": new_id}), script)
        self.assertEqual(code, 200)
        self.assertNotEqual(other["resourceId"], saved["resourceId"])
        self.assertNotEqual(self.verify_object(new_id, other, checksum), first_key)

    def test_invalid_scripts_are_not_registered(self):
        for name, script in (("empty.py", b""), ("main.zip", b"pass"), ("binary.py", b"\x00")):
            with self.subTest(file=name):
                request_id = uuid.uuid4()
                path = "/api/resources?" + urlencode({"fileName": name, "requestId": request_id})
                self.assertEqual(admin(path, script)[0], 400)
                self.assertEqual(admin("/api/resources?requestId=" + str(request_id))[1]["total"], 0)

    def test_chunked_default_limit(self):
        chunk = b"#" * 65536
        limit = 100 * 1024 * 1024
        checksum = hashlib.sha256()

        def chunks(extra):
            for _ in range(limit // len(chunk)):
                if not extra:
                    checksum.update(chunk)
                yield chunk
            if extra:
                yield b"\n"

        for extra in (False, True):
            request_id = uuid.uuid4()
            path = "/api/resources?" + urlencode({"fileName": "boundary.py", "requestId": request_id})
            code, result = admin(path, chunks(extra))
            self.assertEqual(code, 413 if extra else 200, result)
            _, page = admin("/api/resources?requestId=" + str(request_id))
            self.assertEqual(page["total"], 0 if extra else 1)
            if not extra:
                self.assertEqual(result["sizeBytes"], limit)
                self.verify_object(request_id, result, checksum.hexdigest())
