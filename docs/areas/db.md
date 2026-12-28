# Database navigation

`lmclient db` explores an unfamiliar database by following its constraint
metadata. Primary and foreign keys come from JDBC, so no model or mapping file is
needed. It works on every bundled driver: PostgreSQL, SQL Server, SQLite, H2 and
DuckDB.

## Commands

| Command | Answers |
| --- | --- |
| `db tables [--schema S] [--like TEXT] [--kind table\|view] [--sort name\|rows\|bytes\|refs] [--exact]` | What is here, how big is it, how connected is it |
| `db find TEXT` | Which tables and columns have TEXT in their name |
| `db describe TABLE` | Columns, primary key position, foreign key targets |
| `db head TABLE [--where COND]... [--order [-]COLUMN] [--limit N]` | First rows, 10 by default |
| `db profile TABLE [--where COND]...` | Nulls, distinct values, minimum and maximum per column |
| `db refs TABLE` | Foreign keys held by the table (`out`) and pointing at it (`in`) |
| `db related TABLE [--where COND]... [--all]` | For the selected rows, how many rows sit behind each foreign key |
| `db follow TABLE [--where COND]... --to STEP[,STEP...]` | The related rows themselves, any number of hops away |
| `db path TABLE TABLE [--limit N]` | Shortest foreign key paths, each with a ready-to-run join |
| `db graph [TABLE] [--depth N] [--format mermaid]` | Foreign keys as edges, or as a Mermaid ER diagram |

- `COND` is `COLUMN=VALUE`, or `!=`, `<`, `<=`, `>`, `>=`, `COLUMN~LIKE_PATTERN`,
  or `'COLUMN is [not] null'`. Repeated `--where` options are combined with AND.
- `STEP` is `TABLE`. When several foreign keys connect the two tables, the error
  lists them; pick one with `TABLE:FK`. A self reference also needs a direction,
  `TABLE:FK:out` for the parent or `TABLE:FK:in` for the children.
- `TABLE` is `NAME` or `SCHEMA.NAME`. Exact case wins, then a unique
  case-insensitive match; the connection's current schema breaks ties.

## A typical session

```sh
export LMCLIENT_URL=jdbc:postgresql://127.0.0.1:5432/shop LMCLIENT_USER=app LMCLIENT_PASSWORD=...
lmclient db tables --sort bytes
lmclient db describe orders
lmclient db head orders --where status=open --order -created --limit 3 --format record
lmclient db related orders --where id=1042
lmclient db follow orders --where id=1042 --to order_line,product
lmclient db path customer product
```

## Output

`--format` is `table` (default), `record` (one line per column, for wide tables),
`csv` or `json`. JSON uses the shared envelope, and errors use it too:

```json
{"ok":true,"result":{"truncated":false,"rows":[{"id":1}]}}
```

When a limit hides rows, `truncated` is true in JSON; other formats say so on
stderr. Exit codes are 0, 2 for usage and 3 for a database failure.

## Limits

- Row counts are engine estimates unless `--exact` is given. Null means unknown:
  PostgreSQL has no estimate before the first ANALYZE, SQLite never has one, and
  only PostgreSQL and SQL Server report bytes.
- A table or view that cannot be counted with `--exact` gets a null count and a
  warning on stderr; the rest of the list is unaffected.
- Only declared constraints are followed. A schema that relies on naming
  conventions instead of foreign keys shows no edges.
- `related` counts and `profile` scans can be slow on large tables; raise
  `--timeout` (seconds, default 30).
- The commands only generate SELECT statements, with quoted identifiers and bound
  values. The connection itself is not forced read-only.
- These commands are CLI only; the lmscript host API is unchanged.

## Tests

```sh
python3 scripts/test-db.py target/lmclient-0.2.0-all.jar
```

The embedded engines always run. Set `LMCLIENT_POSTGRES_URL` / `_USER` /
`_PASSWORD` and `LMCLIENT_MSSQL_URL` / `_USER` / `_PASSWORD` to add real servers;
each run creates and drops its own schemas or databases. `test-network.py` calls
this suite when a server is configured, which is how CI covers the native binary.
