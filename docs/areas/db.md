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
| `db follow TABLE [--where COND]... --to STEP[,STEP...]` | The related rows themselves, any number of hops away. If a step is not directly connected, the error names the steps in between |
| `db join FIELDS [--where TABLE.COND]... [--via CHAIN]... [--avoid NAMES] [--brief]` | The fields you want, given the fields you know |
| `db path TABLE TABLE [--avoid NAMES] [--limit N]` | Shortest foreign key paths, each with a ready-to-run join |
| `db graph [TABLE] [--depth N] [--format mermaid]` | Foreign keys as edges, or as a Mermaid ER diagram |
| `db dump [--schema S] [--rows exact\|estimate\|none] [--output FILE]` | The whole schema with its constraints, plus row counts, as JSON |

- `COND` is `COLUMN=VALUE`, or `!=`, `<`, `<=`, `>`, `>=`, `COLUMN~LIKE_PATTERN`,
  or `'COLUMN is [not] null'`. Repeated `--where` options are combined with AND.
- `STEP` is `TABLE`. When several foreign keys connect the two tables, the error
  lists them; pick one with `TABLE:FK`. A self reference also needs a direction,
  `TABLE:FK:out` for the parent or `TABLE:FK:in` for the children.
- `TABLE` is `NAME` or `SCHEMA.NAME`. Exact case wins, then a unique
  case-insensitive match; the connection's current schema breaks ties.

## Join by naming fields

`db join` takes the tables or fields wanted and the conditions known, finds the
foreign key path between them, and runs the join:

```sh
lmclient db join order_line --where customer.email=ann@example.com
lmclient db join order_line.quantity,product.name --where customer.id=7 --brief
```

- `FIELDS` is a comma-separated list of `TABLE` (all of its columns) or
  `TABLE.COLUMN`. Conditions and `--order` always use `TABLE.COLUMN`.
- The output has the wanted fields, every field of the tables in the conditions,
  and the key fields along the path. `--brief` keeps only the wanted fields and the
  condition fields. Columns are labelled `table.column`.
- The joins used are listed on stderr, or under `joins` and `sql` in JSON.
  `--format sql` prints the statement without running it.
- When several paths are equally short, nothing is guessed: the command fails and
  prints each one as a `--via` option to copy. `--via` is a chain that starts at a
  table and continues with `STEP`s; repeat it for branches.
- `--avoid` removes foreign keys by name, by key column or by table. It suits audit
  columns that connect everything, such as `--avoid created_by,updated_by`.
- The shortest path is not always the meaningful one. Check the listed joins.
- Joins are inner joins, so rows without a match are left out, and a row repeats
  once per match. Each table is joined once; use `follow` for self references.

## Dump

`db dump` writes one JSON document. `tables` holds the structure: columns with
types and defaults, primary keys, foreign keys, unique constraints and indexes, and
check constraints. `snapshot` holds the row counts and when they were taken. They
describe that moment only, so compare dumps by `tables`:

```json
{"format": "lmclient.schema/1", "product": "PostgreSQL",
 "tables": [{"table": "public.orders", "type": "TABLE", "columns": [], "primary_key": ["id"],
             "foreign_keys": [], "unique": [], "checks": []}],
 "snapshot": {"taken_at": "2026-12-28T04:00:00Z", "row_counts": "exact", "rows": {"public.orders": 1042}}}
```

Views are listed without a count. SQLite does not report check constraints.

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
`csv` or `json`. JSON uses the shared envelope, and errors use it too
(a successful `dump` is the bare document):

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
