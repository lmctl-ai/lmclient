package ai.lmctl.lmclient.areas;

import ai.lmctl.lmclient.Credentials;
import ai.lmctl.lmclient.Drivers;
import ai.lmctl.lmclient.core.Database;
import ai.lmctl.lmclient.core.DatabaseException;
import ai.lmctl.lmclient.core.Env;
import ai.lmctl.lmclient.core.Navigator;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@code lmclient db ...}: explore a database by following its constraint metadata. */
public final class DbArea {
    private DbArea() {}

    private static final Set<String> COMMON = Set.of("--url", "--credentials-file", "--format", "--output", "--timeout");
    /** Command -> accepted options and the number of positional arguments (minimum, maximum). */
    private record Command(int minimum, int maximum, Set<String> options) {}
    private static final Map<String, Command> COMMANDS = Map.ofEntries(
        Map.entry("tables", new Command(0, 0, Set.of("--schema", "--like", "--kind", "--exact", "--sort"))),
        Map.entry("describe", new Command(1, 1, Set.of())),
        Map.entry("head", new Command(1, 1, Set.of("--where", "--order", "--limit"))),
        Map.entry("refs", new Command(1, 1, Set.of())),
        Map.entry("related", new Command(1, 1, Set.of("--where", "--all"))),
        Map.entry("follow", new Command(1, 1, Set.of("--where", "--to", "--order", "--limit"))),
        Map.entry("path", new Command(2, 2, Set.of("--limit", "--avoid"))),
        Map.entry("find", new Command(1, 1, Set.of())),
        Map.entry("profile", new Command(1, 1, Set.of("--where"))),
        Map.entry("graph", new Command(0, 1, Set.of("--depth"))),
        Map.entry("join", new Command(1, 1, Set.of("--where", "--via", "--avoid", "--order", "--limit", "--brief"))),
        Map.entry("dump", new Command(0, 0, Set.of("--schema", "--rows"))));
    private static final Set<String> FLAGS = Set.of("--exact", "--all", "--brief");

    public static int run(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("--help")) { usage(); return args.length == 0 ? 2 : 0; }
        // Decided before parsing so that usage errors honour the requested format too.
        boolean json = false;
        for (int i = 0; i + 1 < args.length; i++) if (args[i].equals("--format") && args[i + 1].equals("json")) json = true;
        try { return execute(args); }
        catch (IllegalArgumentException e) { if (!json) throw e; return Envelope.fail("USAGE", e.getMessage()); }
        catch (DatabaseException e) { if (!json) throw e; return Envelope.fail("DB_ERROR", e.getMessage()); }
    }

    private static int execute(String[] args) throws Exception {
        Command command = COMMANDS.get(args[0]);
        if (command == null) throw new IllegalArgumentException("unknown db command; run lmclient db --help");
        Map<String, String> options = new LinkedHashMap<>();
        List<String> where = new ArrayList<>(), via = new ArrayList<>(), names = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String option = args[i];
            if (!option.startsWith("--")) { names.add(option); continue; }
            if (!COMMON.contains(option) && !command.options().contains(option)) throw new IllegalArgumentException("db " + args[0] + " does not take " + option);
            if (FLAGS.contains(option)) { options.put(option, "true"); continue; }
            if (i + 1 == args.length) throw new IllegalArgumentException(option + " requires a value");
            String value = args[++i];
            if (option.equals("--where")) where.add(value);
            else if (option.equals("--via")) via.add(value);
            else if (options.put(option, value) != null) throw new IllegalArgumentException("duplicate option " + option);
        }
        if (names.size() < command.minimum() || names.size() > command.maximum())
            throw new IllegalArgumentException("db " + args[0] + " takes " + (command.minimum() == command.maximum() ? "" : command.minimum() + " to ") + command.maximum() + " name(s)");
        String format = options.getOrDefault("--format", args[0].equals("dump") ? "json" : "table");
        Set<String> formats = switch (args[0]) {
            case "graph" -> Set.of("table", "csv", "json", "record", "mermaid");
            case "join" -> Set.of("table", "csv", "json", "record", "sql");
            case "dump" -> Set.of("json");
            default -> Set.of("table", "csv", "json", "record");
        };
        if (!formats.contains(format)) throw new IllegalArgumentException("--format must be one of " + formats.stream().sorted().toList());
        int limit = number(options, "--limit", args[0].equals("path") ? 5 : 10, 100_000);
        int depth = number(options, "--depth", 1, 100);
        int timeout = number(options, "--timeout", Database.DEFAULT_QUERY_TIMEOUT_SECONDS, 3600);
        if (args[0].equals("follow") && !options.containsKey("--to")) throw new IllegalArgumentException("db follow requires --to TABLE[,TABLE...]");

        String rows = options.getOrDefault("--rows", "exact");
        if (!Set.of("exact", "estimate", "none").contains(rows)) throw new IllegalArgumentException("--rows must be exact, estimate or none");
        List<String> avoid = options.containsKey("--avoid") ? List.of(options.get("--avoid").split(",")) : List.of();
        String kind = options.get("--kind");
        if (kind != null && !kind.equals("table") && !kind.equals("view")) throw new IllegalArgumentException("--kind must be table or view");

        String url = options.getOrDefault("--url", Env.get("LMCLIENT_URL"));
        Credentials.validateUrl(url);
        Drivers.register();
        var properties = Credentials.read(options.getOrDefault("--credentials-file", Env.get("LMCLIENT_CREDENTIALS_FILE")));
        properties.setProperty("lmclient.maxRows", "1000000"); // Catalog-sized results; row pages carry their own limit.
        properties.setProperty("lmclient.queryTimeoutSeconds", Integer.toString(timeout));
        Navigator.Page page = null;
        Navigator.Joined joined = null;
        String document = null;
        try (var database = Database.connect(url, properties)) {
            var navigator = new Navigator(database);
            var first = names.isEmpty() || Set.of("find", "join").contains(args[0]) ? null : navigator.resolve(names.get(0));
            if (args[0].equals("dump")) document = navigator.dump(options.get("--schema"), rows);
            else if (args[0].equals("join")) {
                joined = navigator.join(List.of(names.get(0).split(",")), where, via, avoid, options.get("--order"), options.containsKey("--brief"), limit, !format.equals("sql"));
                page = joined.page();
                if (format.equals("sql")) document = joined.sql() + ";\n";
            } else page = switch (args[0]) {
                case "tables" -> whole(navigator.tables(options.get("--schema"), options.get("--like"), kind, options.containsKey("--exact"), options.getOrDefault("--sort", "name")));
                case "describe" -> whole(navigator.describe(first));
                case "head" -> navigator.head(first, where, options.get("--order"), limit);
                case "refs" -> whole(navigator.refs(first));
                case "related" -> whole(navigator.related(first, where, options.containsKey("--all")));
                case "follow" -> navigator.follow(first, where, List.of(options.get("--to").split(",", -1)), options.get("--order"), limit);
                case "path" -> navigator.path(first, navigator.resolve(names.get(1)), avoid, limit);
                case "find" -> whole(navigator.find(names.get(0)));
                case "profile" -> whole(navigator.profile(first, where));
                case "graph" -> whole(navigator.graph(first, depth));
                default -> throw new IllegalStateException("unhandled db command");
            };
            navigator.warnings().forEach(warning -> System.err.println("lmclient: " + warning));
        }
        String joins = joined == null ? "" : ",\"joins\":[" + String.join(",", joined.joins().stream().map(Envelope::quote).toList()) + "],\"sql\":" + Envelope.quote(joined.sql());
        if (joined != null && !format.equals("json")) joined.joins().forEach(line -> System.err.println("lmclient: joined " + line));
        String text = document != null ? document : switch (format) {
            case "json" -> "{\"ok\":true,\"result\":{\"truncated\":" + page.truncated() + joins + ",\"rows\":" + Database.json(page.result()).strip() + "}}\n";
            case "csv" -> Database.csv(page.result());
            case "record" -> Database.record(page.result());
            case "mermaid" -> Navigator.mermaid(page.result());
            default -> Database.table(page.result());
        };
        if (options.containsKey("--output")) Files.writeString(Path.of(options.get("--output")), text, StandardCharsets.UTF_8);
        else System.out.print(text);
        if (page != null && page.truncated() && !format.equals("json")) System.err.println("lmclient: more results exist; raise --limit (now " + limit + ")");
        return 0;
    }

    private static Navigator.Page whole(Database.QueryResult result) { return new Navigator.Page(result, false); }

    private static int number(Map<String, String> options, String name, int fallback, int maximum) {
        String value = options.get(name);
        if (value == null) return fallback;
        try {
            int parsed = Integer.parseInt(value);
            if (parsed >= 1 && parsed <= maximum) return parsed;
        } catch (NumberFormatException ignored) { /* Reported below. */ }
        throw new IllegalArgumentException(name + " must be between 1 and " + maximum);
    }

    private static void usage() {
        System.out.println("""
            lmclient db: navigate a database through its constraint metadata (generates SELECT statements only)
            lmclient db tables [--schema S] [--like TEXT] [--kind table|view] [--sort name|rows|bytes|refs] [--exact]
            lmclient db find TEXT                       tables and columns whose name contains TEXT
            lmclient db describe TABLE                  columns, primary key, foreign key targets
            lmclient db head TABLE [--where COND]... [--order [-]COLUMN] [--limit N]
            lmclient db profile TABLE [--where COND]... nulls, distinct, min and max per column (full scan)
            lmclient db refs TABLE                      foreign keys out of and into TABLE
            lmclient db related TABLE [--where COND]... [--all]     row count behind each foreign key
            lmclient db follow TABLE [--where COND]... --to STEP[,STEP...] [--order [-]COLUMN] [--limit N]
            lmclient db path TABLE TABLE [--avoid NAME[,NAME...]] [--limit N]    shortest foreign key paths, with join SQL
            lmclient db join FIELDS [--where TABLE.COND]... [--via TABLE,STEP[,STEP...]]... [--avoid NAME[,NAME...]]
                                 [--order [-]TABLE.COLUMN] [--brief] [--limit N] [--format sql]
            lmclient db dump [--schema S] [--rows exact|estimate|none] [--output FILE]    whole schema as JSON
            lmclient db graph [TABLE] [--depth N] [--format mermaid]
            COND: COLUMN=VALUE, !=, <, <=, >, >=, COLUMN~LIKE_PATTERN, or 'COLUMN is [not] null'; repeated --where is AND.
            FIELDS: TABLE or TABLE.COLUMN, comma separated. join finds the path between these and the --where tables.
            NAME: a foreign key, key column or table that paths must not use.
            STEP: TABLE, TABLE:FK or TABLE:FK:out|in when several foreign keys connect the two tables.
            TABLE: NAME or SCHEMA.NAME, case-insensitive when unambiguous.
            Common: --url JDBC_URL --credentials-file FILE --format table|record|csv|json --output FILE --timeout SECONDS
            Row counts are engine estimates unless --exact; unknown figures are null.
            """);
    }
}
