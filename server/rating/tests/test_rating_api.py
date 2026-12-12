from contextlib import closing
import importlib.util
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
from threading import Thread
from unittest import TestCase
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

SOURCE = Path(__file__).resolve().parents[1] / "lxchat-rating-api.py"
SPEC = importlib.util.spec_from_file_location("rating_api", SOURCE)
API = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(API)


class RatingApiTests(TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.db_path = str(Path(directory.name) / "ratings.db")
        config = patch.object(API, "DB_PATH", self.db_path)
        config.start()
        self.addCleanup(config.stop)

    def test_server_startup_is_idempotent_and_preserves_existing_feedback(self):
        API.initialize_db()
        with closing(sqlite3.connect(self.db_path)) as conn, conn:
            conn.execute("INSERT INTO ratings (rating, created_at) VALUES (3, 'prior')")
        API.initialize_db()
        with closing(sqlite3.connect(self.db_path)) as conn:
            self.assertEqual([(3,)], conn.execute("SELECT rating FROM ratings").fetchall())

    def test_http_submissions_close_connections_without_schema_queries(self):
        executed = []
        connections = []
        closed = []

        class RecordingConnection(sqlite3.Connection):
            def close(self):
                closed.append(self)
                super().close()

        def connect():
            conn = sqlite3.connect(self.db_path, factory=RecordingConnection)
            conn.set_trace_callback(executed.append)
            connections.append(conn)
            return conn

        with patch.object(API, "connect_db", connect):
            API.initialize_db()
            with API.ThreadedHTTPServer(("127.0.0.1", 0), API.RatingHandler) as server:
                worker = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01})
                worker.start()
                try:
                    url = f"http://127.0.0.1:{server.server_port}/api/rating"
                    for rating in (5, 4):
                        request = Request(url, json.dumps({"rating": rating}).encode(), method="POST")
                        with urlopen(request, timeout=5) as response:
                            self.assertEqual(200, response.status)
                            self.assertEqual({"ok": True}, json.load(response))
                    invalid = Request(url, json.dumps({"rating": True}).encode(), method="POST")
                    with self.assertRaises(HTTPError) as response:
                        urlopen(invalid, timeout=5)
                    self.assertEqual(400, response.exception.code)
                    response.exception.close()
                finally:
                    server.shutdown()
                    worker.join()

        self.assertEqual(3, len(connections))
        self.assertCountEqual(connections, closed)
        self.assertEqual(1, sum(stmt.lstrip().startswith("CREATE TABLE") for stmt in executed))
        with closing(sqlite3.connect(self.db_path)) as conn:
            self.assertEqual([(5,), (4,)], conn.execute("SELECT rating FROM ratings ORDER BY id").fetchall())
