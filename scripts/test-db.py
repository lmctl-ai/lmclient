#!/usr/bin/env python3
"""Check `lmclient db` navigation on every embedded engine, plus configured PostgreSQL and SQL Server.

Each engine gets the same small schema: composite keys, two foreign keys between
one pair of tables, a self reference, an empty table and more rows than the default limit.
"""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import uuid
from jvm_noise import java_command, strip_jvm_noise

if len(sys.argv) != 2:
    raise SystemExit("usage: test-db.py PATH_TO_LMCLIENT_OR_JAR")
COMMAND = java_command(sys.argv[1])
SETUP = """
CREATE TABLE site(id INTEGER PRIMARY KEY, name VARCHAR(40) NOT NULL, opened DATE);
CREATE TABLE agent(id INTEGER PRIMARY KEY, name VARCHAR(40), home_site INTEGER, work_site INTEGER, boss INTEGER,
  CONSTRAINT fk_home FOREIGN KEY(home_site) REFERENCES site(id),
  CONSTRAINT fk_work FOREIGN KEY(work_site) REFERENCES site(id),
  CONSTRAINT fk_boss FOREIGN KEY(boss) REFERENCES agent(id));
CREATE TABLE shift(agent_id INTEGER, slot INTEGER, label VARCHAR(20), PRIMARY KEY(agent_id, slot),
  CONSTRAINT fk_shift_agent FOREIGN KEY(agent_id) REFERENCES agent(id));
CREATE TABLE activity(id INTEGER PRIMARY KEY, agent_id INTEGER, slot INTEGER,
  CONSTRAINT fk_activity_shift FOREIGN KEY(agent_id, slot) REFERENCES shift(agent_id, slot));
CREATE TABLE lonely(id INTEGER PRIMARY KEY);
INSERT INTO site VALUES(1,'Dallas','2020-01-01'),(2,'Austin','2021-06-01'),(3,'Pune',NULL);
INSERT INTO agent VALUES(1,'Ann',1,1,NULL);
INSERT INTO agent VALUES(2,'Bob',1,2,1),(3,'O''Neil',2,2,1);
INSERT INTO shift VALUES(1,1,'early'),(1,2,'late'),(2,1,'early');
INSERT INTO activity VALUES(1,1,1),(2,1,1),(3,1,2),(4,2,1),(5,NULL,1),(6,NULL,1),(7,NULL,1),(8,NULL,1),(9,NULL,1),(10,NULL,1),(11,NULL,1);
"""

def invoke(url, *args, env=None):
    # Many short JVM runs: the C1 compiler alone halves the suite. Native binaries ignore this.
    environment = {**os.environ, "JAVA_TOOL_OPTIONS": "-XX:TieredStopAtLevel=1", **(env or {})}
    process = subprocess.run(COMMAND + list(args) + ["--url", url], text=True, encoding="utf-8",
                             capture_output=True, timeout=90, env=environment)
    return process.returncode, process.stdout, strip_jvm_noise(process.stderr)

def exercise(part, engine, url, env=None, schema=None):
    checks = 0
    def ok(*args):
        nonlocal checks
        code, out, err = invoke(url, "db", *args, "--format", "json", env=env)
        assert code == 0, (engine, args, code, out, err)
        checks += 1
        return json.loads(out)["result"]
    def rows(*args):
        return [{k.lower(): v for k, v in row.items()} for row in ok(*args)["rows"]]
    def usage(message, *args):
        nonlocal checks
        code, out, err = invoke(url, "db", *args, "--format", "json", env=env)
        error = json.loads(out)["error"]
        assert code == 2 and error["code"] == "USAGE" and message in error["message"], (engine, args, code, out)
        checks += 1
    base = lambda name: name.split(".")[-1].lower()
    scope = ["--schema", schema] if schema else []

    code, out, err = invoke(url, "--sql", SETUP, env=env)
    assert code == 0, (engine, "setup", err)
    raw_checks = PARTS[part](engine, ok, rows, usage, base, scope, lambda *args: invoke(url, *args, env=env))
    checks += raw_checks or 0
    return f"{engine} {part}: PASS {checks} checks"

def listing(engine, ok, rows, usage, base, scope, raw):
    tables = {r["table"].lower(): r for r in rows("tables", "--exact", *scope)}
    assert {n: t["rows"] for n, t in tables.items()} == {"site": 3, "agent": 3, "shift": 3, "activity": 11, "lonely": 0}, (engine, tables)
    assert (tables["agent"]["fk_out"], tables["agent"]["fk_in"], tables["activity"]["fk_out"]) == (3, 2, 1), (engine, tables)
    assert [r["table"].lower() for r in rows("tables", "--exact", "--sort", "rows", "--like", "ACT", *scope)] == ["activity"]
    assert "rows_estimate" in rows("tables", *scope)[0]

    described = {r["column"].lower(): r for r in rows("describe", "Shift")}
    assert (described["agent_id"]["pk"], described["slot"]["pk"], described["label"]["pk"]) == (1, 2, None), (engine, described)
    assert "agent.id" in described["agent_id"]["references"].lower()

    page = ok("head", "activity", "--order", "-id")
    assert page["truncated"] and len(page["rows"]) == 10 and list(page["rows"][0].values())[0] == 11, (engine, page)
    assert not ok("head", "activity", "--limit", "11")["truncated"]
    assert [r["id"] for r in rows("head", "agent", "--where", "name=O'Neil")] == [3]
    assert [r["id"] for r in rows("head", "agent", "--where", "name~%n%", "--where", "id<=2")] == [1]
    assert [r["id"] for r in rows("head", "agent", "--where", "boss is null")] == [1]
    assert [r["id"] for r in rows("head", "agent", "--where", "boss is not null", "--where", "id!=2")] == [3]
    assert [r["id"] for r in rows("head", "site", "--where", "opened>2020-12-31")] == [2]

    if engine in ("h2", "postgres", "sqlserver"):  # The other engines return null for a division by zero.
        assert raw("--sql", "CREATE VIEW broken AS SELECT id FROM site WHERE 1 / (id - id) = 1")[0] == 0
        code, out, err = raw("db", "tables", "--exact", "--format", "csv", *scope)
        assert code == 0 and "cannot count" in err and "broken" in err.lower() and out.lower().count("\n") >= 7, (engine, out, err)
        assert [r["table"].lower() for r in rows("tables", "--kind", "view", *scope)] == ["broken"]
        assert "broken" not in [r["table"].lower() for r in rows("tables", "--kind", "table", *scope)]
        usage("must be table or view", "tables", "--kind", "index")

def following(engine, ok, rows, usage, base, scope, raw):
    refs = rows("refs", "agent")
    assert sorted((r["direction"], base(r["table"])) for r in refs) == [("in", "agent"), ("in", "shift"), ("out", "agent"), ("out", "site"), ("out", "site")], (engine, refs)
    composite = [r for r in rows("refs", "activity")]
    assert len(composite) == 1 and composite[0]["columns"].lower() == "agent_id,slot", (engine, composite)
    fk = {r["columns"].lower(): r["fk"] for r in refs if r["direction"] == "out"}

    related = {(r["direction"], r["columns"].lower(), base(r["table"])): r["rows"] for r in rows("related", "agent", "--where", "id=1")}
    assert related == {("out", "home_site", "site"): 1, ("out", "work_site", "site"): 1, ("in", "id", "agent"): 2, ("in", "id", "shift"): 2}, (engine, related)
    assert len(rows("related", "agent", "--where", "id=1", "--all")) == 5

    usage("several foreign keys", "follow", "agent", "--to", "site")
    follow = lambda *args: sorted(r["id"] for r in rows("follow", *args))
    assert follow("agent", "--where", "id=2", "--to", "site:" + fk["work_site"]) == [2]
    assert follow("agent", "--where", "id=2", "--to", "site:" + fk["home_site"]) == [1]
    assert follow("agent", "--where", "id=1", "--to", "agent:" + fk["boss"] + ":in") == [2, 3]
    assert follow("agent", "--where", "id=2", "--to", "agent:" + fk["boss"] + ":out") == [1]
    # Two hops through a composite key; the shared parent is returned once.
    assert follow("agent", "--where", "id=1", "--to", "shift,activity") == [1, 2, 3]
    assert follow("activity", "--where", "agent_id=1", "--to", "shift,agent") == [1]

def finding(engine, ok, rows, usage, base, scope, raw):
    paths = rows("path", "activity", "site")
    assert len(paths) == 2 and all(p["hops"] == 3 for p in paths), (engine, paths)
    code, out, err = raw("--sql", "SELECT COUNT(*) AS n FROM (" + paths[0]["sql"].replace("SELECT *", "SELECT s0.*", 1) + ") q", "--format", "csv")
    assert code == 0 and out.split()[1] == "4", (engine, out, err)
    assert ok("path", "activity", "site", "--limit", "1")["truncated"]
    assert rows("path", "lonely", "site") == []

    found = rows("find", "SITE")
    assert {(r["table"].lower(), (r["column"] or "").lower()) for r in found} >= {("site", ""), ("agent", "home_site")}, (engine, found)
    profile = {r["column"].lower(): r for r in rows("profile", "activity")}
    assert (profile["agent_id"]["nulls"], profile["agent_id"]["distinct"], profile["id"]["max"]) == (7, 2, 11), (engine, profile)
    assert len(rows("graph", "shift")) == 3 and len(rows("graph", "activity", "--depth", "3")) == 5

    code, out, err = raw("db", "graph", "shift", "--format", "mermaid")
    assert code == 0 and out.startswith("erDiagram\n") and "||--o{" in out, (engine, out)
    code, out, err = raw("db", "head", "site", "--limit", "1", "--format", "record")
    assert code == 0 and "-- row 1" in out and "more results exist" in err, (engine, out, err)
    usage("no such table", "head", "missing")
    usage("no such column", "head", "site", "--where", "nope=1")
    usage("not a valid", "head", "site", "--where", "id=abc")
    usage("does not take", "refs", "site", "--limit", "3")
    usage("between 1 and", "head", "site", "--limit", "0")
    usage("requires --to", "follow", "site")
    return 3

PARTS = {"listing": listing, "following": following, "paths": finding}

with tempfile.TemporaryDirectory(prefix="lmclient-db-") as directory:
    root = Path(directory).as_posix()
    # Every part owns its database, so all of them run at once.
    jobs = [job for part in PARTS for job in (
        (part, "sqlite", f"jdbc:sqlite:{root}/{part}.sqlite"),
        (part, "h2", f"jdbc:h2:{root}/{part}", None, "PUBLIC"),
        (part, "duckdb", f"jdbc:duckdb:{root}/{part}.duckdb"))]
    cleanup = []
    def server(engine, prefix):
        """One disposable namespace per part: a schema on PostgreSQL, a database on SQL Server."""
        url = os.environ.get(prefix + "_URL")
        if not url:
            print(f"{engine}: SKIP ({prefix}_URL not configured)")
            return
        env = {"LMCLIENT_" + key: os.environ[prefix + "_" + key] for key in ("USER", "PASSWORD") if os.environ.get(prefix + "_" + key)}
        kind = "SCHEMA" if engine == "postgres" else "DATABASE"
        for part in PARTS:
            name = "lmclient_nav_" + uuid.uuid4().hex[:12]
            assert invoke(url, "--sql", f"CREATE {kind} {name}", env=env)[0] == 0, f"{engine} setup failed"
            cleanup.append((url, f"DROP {kind} {name}" + (" CASCADE" if engine == "postgres" else ""), env))
            if engine == "postgres":
                jobs.append((part, engine, url + ("&" if "?" in url else "?") + "currentSchema=" + name, env, name))
            else:
                jobs.append((part, engine, re.sub(r"(?i)databaseName=[^;]*", "databaseName=" + name, url), env))
    try:
        server("postgres", "LMCLIENT_POSTGRES")
        server("sqlserver", "LMCLIENT_MSSQL")
        with ThreadPoolExecutor(min(len(jobs), os.cpu_count() or 2)) as pool:
            for line in pool.map(lambda job: exercise(*job), jobs):
                print(line)
    finally:
        for url, sql, env in cleanup:
            invoke(url, "--sql", sql, env=env)
