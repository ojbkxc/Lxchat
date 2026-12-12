"""Exercise the released Room v25 SQL schema with the production v25→v26 SQL."""

from contextlib import closing
import json
from pathlib import Path
import re
import sqlite3
from tempfile import TemporaryDirectory
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCHEMAS = ROOT / "app/schemas/com.lxseek.chat.data.local.ChatDatabase"
MIGRATION = ROOT / "app/src/main/java/com/lxseek/chat/data/local/migration/Migration25To26.kt"


def schema_objects(db):
    return db.execute(
        "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' "
        "ORDER BY type, name"
    ).fetchall()


def load_schema(version):
    return json.loads((SCHEMAS / f"{version}.json").read_text(encoding="utf-8"))["database"]


def create_schema(db, schema):
    for table in schema["entities"]:
        name = table["tableName"]
        db.execute(table["createSql"].replace("${TABLE_NAME}", name))
        for index in table.get("indices", []):
            db.execute(index["createSql"].replace("${TABLE_NAME}", name))
    for query in schema["setupQueries"]:
        db.execute(query)


def inspect_table(db, name):
    # ALTER TABLE appends the column, while Room's CREATE TABLE places it next
    # to the other message fields. Room checks columns by name, not ordinal.
    columns = sorted(row[1:] for row in db.execute(f"PRAGMA table_info(`{name}`)"))
    foreign_keys = db.execute(f"PRAGMA foreign_key_list(`{name}`)").fetchall()
    indexes = sorted(row[1:] for row in db.execute(f"PRAGMA index_list(`{name}`)"))
    return columns, foreign_keys, indexes


class RoomMigrationFixtureTest(unittest.TestCase):
    def test_v25_existing_messages_and_relations_survive_quote_column_migration(self):
        previous, current = load_schema(25), load_schema(26)
        self.assertEqual(25, previous["version"])
        self.assertEqual(26, current["version"])
        source = MIGRATION.read_text(encoding="utf-8")
        self.assertRegex(source, r"Migration\(25,\s*26\)")
        # This migration is one direct execSQL call. If it becomes more complex, update
        # the fixture instead of silently testing a stale copied statement.
        self.assertEqual(1, source.count("db.execSQL("))
        statement = re.search(r'db\.execSQL\("([^"\n]+)"\)', source)
        self.assertIsNotNone(statement, "expected one literal SQL migration statement")

        with TemporaryDirectory() as folder:
            file = Path(folder) / "lxchat_db"
            with closing(sqlite3.connect(file)) as db, db:
                db.execute("PRAGMA foreign_keys = ON")
                create_schema(db, previous)
                db.execute("PRAGMA user_version = 25")
                db.execute(
                    "INSERT INTO conversations (id,title,lastUpdated,origin,graduated,"
                    "draftText,hasUnreadGeneration,pinned,pinnedAt) "
                    "VALUES (?, ?, 42, 'user', 0, 'draft', 0, 0, 0)",
                    ("c", "存量会话"),
                )
                db.execute(
                    "INSERT INTO runs (id,conversationId,status,startedAt,lastCheckpointAt,"
                    "currentPass,legacyAmbiguous) VALUES ('r','c','COMPLETED',1,2,0,0)"
                )
                db.executemany(
                    "INSERT INTO messages (id,conversationId,parentId,text,images,tokenCount,"
                    "status,participant,timestamp,runId,runSequence) "
                    "VALUES (?, 'c', ?, ?, '[]', 0, 'SUCCESS', ?, ?, 'r', ?)",
                    [
                        ("m1", None, "旧消息", "USER", 1, 1),
                        ("m2", "m1", "旧答复", "MODEL", 2, 2),
                    ],
                )
                before = {table: db.execute(f"SELECT * FROM {table} ORDER BY id").fetchall()
                          for table in ("conversations", "runs", "messages")}
                old_schema = schema_objects(db)
                self.assertEqual([], db.execute("PRAGMA foreign_key_check").fetchall())

            with closing(sqlite3.connect(file)) as db:
                db.execute("PRAGMA foreign_keys = ON")
                self.assertEqual((25,), db.execute("PRAGMA user_version").fetchone())
                # Mirror SQLite's transactional DDL; the Android Room wrapper also
                # validates identity and owns the version update (not tested here).
                db.execute("BEGIN")
                db.execute(statement.group(1))
                db.commit()

            with closing(sqlite3.connect(file)) as db, db:
                db.execute("PRAGMA foreign_keys = ON")
                self.assertEqual([], db.execute("PRAGMA foreign_key_check").fetchall())
                self.assertEqual(("ok",), db.execute("PRAGMA integrity_check").fetchone())
                for table in ("conversations", "runs"):
                    self.assertEqual(before[table], db.execute(f"SELECT * FROM {table} ORDER BY id").fetchall())
                self.assertEqual(
                    [row + (None,) for row in before["messages"]],
                    db.execute("SELECT * FROM messages ORDER BY id").fetchall(),
                )
                self.assertEqual(
                    [row for row in old_schema if row[:2] != ("table", "messages")],
                    [row for row in schema_objects(db) if row[:2] != ("table", "messages")],
                )
                # Compare the migrated structure with a fresh schema exported by Room
                # from the v26 Android build, not a hand-maintained expected column list.
                with closing(sqlite3.connect(":memory:")) as fresh:
                    create_schema(fresh, current)
                    for entity in current["entities"]:
                        table = entity["tableName"]
                        with self.subTest(table=table):
                            self.assertEqual(inspect_table(fresh, table), inspect_table(db, table))
                column = db.execute("PRAGMA table_info(messages)").fetchall()[-1]
                self.assertEqual(("replyToJson", "TEXT", 0, None, 0), column[1:])
                reply = json.dumps({"messageId": "m1", "senderName": "user", "textSnippet": "旧消息"})
                db.execute("UPDATE messages SET replyToJson=? WHERE id='m2'", (reply,))
                self.assertEqual(reply, db.execute("SELECT replyToJson FROM messages WHERE id='m2'").fetchone()[0])


if __name__ == "__main__":
    unittest.main()
