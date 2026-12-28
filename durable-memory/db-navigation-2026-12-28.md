# Database navigation (`lmclient db`)

Added 2026-12-28. Usage is in [docs/areas/db.md](../docs/areas/db.md).

## Design decisions

- `core/Navigator` reads the whole schema once per run and answers from memory.
  `areas/DbArea` only parses options and formats output.
- pgjdbc accepts a null table in `getPrimaryKeys` and `getImportedKeys`, meaning
  every table. That is two catalog queries instead of two per table. Other drivers
  require a table name, so they are read per table.
- `follow` and `related` use nested `EXISTS`, not joins or row-by-row lookups. Each
  destination row appears once and key values never leave the database.
- SQLite foreign keys come from `pragma_foreign_key_list`; it is the only source with
  the constraint id that composite keys are grouped by. Those keys are named `fk<id>`.
- Every page fetches one row beyond the limit, so truncation is reported, not guessed.
- The host API in `HostApi` was left alone: `test.sh` pins its schema hash and
  released scripts compile against it.

## Fixed along the way

- PostgreSQL array columns failed with "unsupported JDBC result type".
- `--format table` printed `byte[]` as a Java object reference; it is hex now, as in CSV.

## Local test traps

- `test-http.py` and `test-oauth.py` need the compiler CI pins for lmmock
  (`@lmctl-ai/lmctl@0.2.448` through `LMMOCK_LMSCRIPT_JS`). With a newer `lmscript`
  on PATH they fail with "Unknown option --no-preflight".
- DuckDB rejects a multi-row insert whose rows reference each other.

## Ideas not built

- Inferred relationships for schemas without declared foreign keys.
- `db` commands in the lmscript host API.
