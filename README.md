# lmclient

Documentation: [Quick reference](https://www.lmctl.com/tools/lmclient/) · [LLM skill](https://www.lmctl.com/tools/lmclient/skill.html) · [Guide](https://www.lmctl.com/tools/lmclient/guide.html) · [Reference](https://www.lmctl.com/tools/lmclient/reference.html)

**A scriptable protocol client in one native executable: JDBC databases plus Redis, mail, message queues, MQTT and MongoDB, for queries, exports, schema inspection and visual results.**

| Query chart | ER diagram | Schema map |
| --- | --- | --- |
| <img src="docs/images/sqlite_sales_trend.png" width="290" alt="SQLite monthly sales trend"> | <img src="docs/images/er_diagram.png" width="290" alt="JDBC entity relationship diagram"> | <img src="docs/images/lmclient_schema_map.png" width="290" alt="Database schema map"> |
| Monthly revenue grouped by SQL, then plotted with lmplot<br>`lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/sqlite_sales_trend.lms` | Primary and foreign keys discovered through JDBC metadata<br>`lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/er_diagram.lms` | Tables and columns queried from JDBC metadata<br>`lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/schema_map.lms` |

## Install lmctl

Everything in this repository runs through [lmctl](https://lmctl.com), the core tool of the lmctl family. Install it once, then run any `.lms` file or raw URL:

```bash
npm install -g @lmctl-ai/lmctl
lmctl autorun examples/duckdb_energy.lms
lmctl autorun https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/duckdb_energy.lms
```

## Quick start

Install the release for your platform, then run a complete example from any empty directory:

```sh
lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/sqlite_sales_trend.lms
```

The example creates an in-memory SQLite database, writes `data/sqlite_sales_trend.csv`, and renders `images/sqlite_sales_trend.png`. The database credentials never enter the output or logs. Linux release binaries require dynamic glibc >= 2.35.

## Examples

Every example is self-contained and binds lmclient plus lmplot by release. Each command writes a CSV result and a PNG chart.

| Example | Story | Run |
| --- | --- | --- |
| `sqlite_sales_trend.lms` | Monthly revenue trend | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/sqlite_sales_trend.lms` |
| `sqlite_inventory.lms` | Warehouse inventory value | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/sqlite_inventory.lms` |
| `sqlite_air_quality.lms` | Rolling PM2.5 average | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/sqlite_air_quality.lms` |
| `sqlite_flights.lms` | Joined route delay ranking | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/sqlite_flights.lms` |
| `h2_budget.lms` | Planned versus actual spend | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/h2_budget.lms` |
| `h2_latency.lms` | API latency envelope | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/h2_latency.lms` |
| `h2_orders.lms` | Order funnel conversion | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/h2_orders.lms` |
| `h2_cohort.lms` | Cohort retention matrix | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/h2_cohort.lms` |
| `duckdb_weather.lms` | Seasonal station temperatures | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/duckdb_weather.lms` |
| `duckdb_energy.lms` | Cumulative energy budget | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/duckdb_energy.lms` |
| `duckdb_returns.lms` | Rolling market returns | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/duckdb_returns.lms` |
| `duckdb_population.lms` | Regional population density | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/duckdb_population.lms` |
| `schema_map.lms` | JDBC tables, columns and primary keys | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/schema_map.lms` |
| `er_diagram.lms` | JDBC primary and foreign key relationship | `lmctl https://raw.githubusercontent.com/lmctl-ai/lmclient/main/examples/er_diagram.lms` |

## Protocol areas

lmclient replaces n8n's non-HTTP connector nodes with one executable and one
output contract. Every area prints exactly one JSON object on stdout,
`{"ok":true,"result":...}` or `{"ok":false,"error":{"code","message"}}`, and
exits 0 on success, 2 on a usage error, 3 on a runtime failure. Connections
come from `--url` or `LMCLIENT_<AREA>_URL`; passwords come from the
environment or `--credentials-file`, never from stdout or stderr.
Each area has a page under [docs/areas/](docs/areas/) and a runnable
`examples/<area>_demo.lms`.

| Area | n8n node | Example |
| --- | --- | --- |
| `db` (JDBC) | Postgres, MySQL, MSSQL, SQLite nodes | `lmclient --url jdbc:sqlite:app.db --sql 'SELECT * FROM orders' --format json` |
| `redis` | Redis | `lmclient redis set greeting hello --url redis://127.0.0.1:6379/0 --ttl 60` |
| `mail` | Send Email, Email Trigger (IMAP) | `lmclient mail send --host 127.0.0.1 --port 3025 --from a@x.test --to b@x.test --subject hi --body 'hello'` |
| `queue` | RabbitMQ | `lmclient queue publish --url amqp://127.0.0.1:5672/ --queue jobs --body hello` |
| `mqtt` | MQTT | `lmclient mqtt pub --url tcp://127.0.0.1:1883 --topic demo --message hello --qos 1` |
| `mongo` | MongoDB | `lmclient mongo find --url mongodb://127.0.0.1:27017 --db shop --collection orders --filter '{"qty":{"$gt":5}}'` |

Database navigation follows primary and foreign keys without writing SQL; see
[docs/areas/db.md](docs/areas/db.md):

```sh
lmclient db tables --url jdbc:sqlite:app.db --sort rows --exact
lmclient db head orders --url jdbc:sqlite:app.db --limit 3
lmclient db follow orders --url jdbc:sqlite:app.db --where id=1042 --to order_line,product
lmclient db join product.name --url jdbc:sqlite:app.db --where customer.id=7
lmclient db dump --url jdbc:sqlite:app.db --output schema.json
```

AWS services are covered by the sibling repository lmaws; HTTP APIs and LLM
providers by lmconn.

## JDBC host API

Inside an lmscript program, bind the host with `_lmcode_ cli="lmclient" install="github:lmctl-ai/lmclient@latest"` (or `_dsl_`). `connect(url)` returns a connection; `exec(sql)` runs DDL or DML; `query(sql)` returns a result. Results expose `csv(path)`, `json(path)`, `rows()`, `number(row, column)` and `text(row, column)`. `tables()`, `columns(table)`, `keys(table)` and `indexes(table)` expose JDBC metadata for schema reports. Use environment variables or a protected credentials file for server credentials.

The embedded `lmcode-java` runtime implements the 226-signature `lmcode_std_v3` standard library and the 10 standard REST and stateless CLI interfaces (`RestGet`..`RestOptions`, `RestHandler`, `CliCommand`, `CliOption`), `:param` / `{param}` route placeholders, `rest_config`, `rest_route`, `rest_serve`, `rest_stop` and `rest_cli(argv)`. Annotated `@"/rows/:id"` (`RestGet`) and `@"count"` (`CliCommand`) handlers can query JDBC connections directly via `rest_cli` or HTTP/1.1 stdio serving.

## Drivers

The native distribution bundles PostgreSQL, SQLite-JDBC, H2, DuckDB and Microsoft SQL Server JDBC drivers. MySQL and MariaDB drivers are not bundled; on the JVM, pass a user supplied driver jar through the CLI build workflow. The release includes driver notices and the GraalVM runtime notice.

Optional drivers are a JVM feature because native-image executables cannot load arbitrary classes after compilation:

```sh
java -jar target/lmclient-0.2.0-all.jar --driver-jar /path/to/driver.jar --driver-class com.example.Driver \
  --url jdbc:example:... --sql 'SELECT 1'
```

`LMCLIENT_MAX_MEMORY_MB` sets the allocation budget (default 4096 MiB; minimum 16 MiB). The Java heap uses at most 75%; each SQLite/DuckDB engine has a one-eighth memory-manager limit. Scripts may keep two native-engine connections and 64 total connections open; closing a connection releases its slot. Stacks, code mappings and native allocations outside the engines' memory managers are additional overhead. The host restarts itself with a startup heap cap when needed. Invalid or non-positive values fail with usage status 2; a runtime budget breach fails with status 3. Results default to 10,000 rows; `--max-rows` accepts up to 1,000,000 and exceeding the limit fails explicitly.

For the JVM distribution on Windows, put non-ASCII SQL in a UTF-8 file and use `--file`; the upstream Java launcher may convert command-line characters through the Windows ANSI code page. Native Windows releases embed a UTF-8 application manifest.

## CLI workflows

```sh
# Explain a query and inspect a schema
lmclient --url jdbc:sqlite:app.db --explain 'SELECT * FROM orders WHERE total > 100'
lmclient --url jdbc:sqlite:app.db --metadata tables --format json
lmclient --url jdbc:sqlite:app.db --metadata columns --table orders --format table

# Export a query, run a SQL file, and compare two schemas
lmclient --url jdbc:sqlite:app.db --sql 'SELECT * FROM orders' --format csv --output orders.csv
lmclient --url jdbc:sqlite:app.db --file migration.sql --format json --output result.json
lmclient --url jdbc:sqlite:app.db --diff-url jdbc:sqlite:reference.db --format json

# Keep credentials in a UTF-8 properties file; lmclient never prints them
lmclient --url jdbc:postgresql://db.example/app \
  --credentials-file credentials.properties --sql 'SELECT 1'
```

## Build

The JVM build requires JDK 21 or newer, Maven, and Python 3. `mvn -q verify` resolves the pinned lmcode-java SDK from `sdk.lock` and runs the JDBC core suites; `test.sh` adds CLI and gallery checks. CI also runs the DSL fixtures and every example with compiler `0.2.482`. Native images require GraalVM for JDK 25 with `native-image`, plus the platform C toolchain; the native profile builds the pinned JDBC JNI archives.

```sh
mvn -q verify
scripts/build-native.sh
```

Native release names are `lmclient-<os>-<arch>` with one executable per platform. The test suite exercises every bundled driver, schema metadata, CSV/JSON export, credential redaction and the five native platform binaries.

Native builds embed only the target's SQLite and DuckDB libraries. Linux links those engines statically; macOS retains DuckDB's universal library and the matching SQLite architecture; Windows retains the x64 libraries. CI inspects GraalVM's embedded-resource inventory as well as running all five drivers and all 14 examples.
