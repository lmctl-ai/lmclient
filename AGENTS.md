# AGENTS.md

lmclient is a scriptable protocol client built as one native executable (Java, Maven, GraalVM native image): JDBC databases plus Redis, mail, message queues, MQTT and MongoDB. It is driven by lmctl/lmscript programs in `examples/`.

## Relationships

```repo-map
repo: lmctl-ai/lmclient
depends_on: lmctl-ai/lmcode-java   # sdk.lock pin
```

## Start here

Read [durable-memory/index.md](durable-memory/index.md) first (architecture, validation, native size, host flags), then README.md.

## Build and test

- `./test.sh` runs the full gate: `mvn -B -q verify`, host-flag checks, version and native-resource checks, `scripts/test-cli.py` and one `scripts/test-<area>.py` per protocol area.
- Layout: `src/` Java sources, `tests/` test inputs, `scripts/` build, native and test scripts, `examples/` lmscript examples, `docs/` site docs and images.
- Version lives in `VERSION`; stamp it with `scripts/stamp-version.sh`, do not edit by hand.

## Rules for agents

- Read the durable memory first, then README.md.
- Never commit or print secrets, tokens or credentials.
- Do not edit pinned or vendored files by hand (`*.lock`, vendored SDK/suite copies); refresh them with the repo's sync scripts.
- Do not touch CI workflows unless the task is about CI. Never force-push.
- Keep documentation Markdown only, one h1 per file, no emoji, no transcripts.
