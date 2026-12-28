package ai.lmctl.lmclient.core;

import java.math.BigDecimal;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Navigates a database through its constraint metadata. The schema is read once from JDBC
 * metadata; every statement issued is a generated SELECT with quoted identifiers and bound values.
 */
public final class Navigator {
    public record TableId(String schema, String name) implements Comparable<TableId> {
        @Override public String toString() { return schema == null || schema.isEmpty() ? name : schema + "." + name; }
        @Override public int compareTo(TableId other) { return toString().compareTo(other.toString()); }
    }
    public record Col(String name, int jdbcType, String typeName, Integer size, boolean nullable, String defaultValue) {}
    /** One foreign key constraint: {@code child.childColumns -> parent.parentColumns}. */
    public record Fk(String name, TableId child, List<String> childColumns, TableId parent, List<String> parentColumns) {}
    /** One traversal of a foreign key. {@code out} means the starting table holds the key. */
    public record Hop(Fk fk, boolean out) {
        TableId from() { return out ? fk.child() : fk.parent(); }
        TableId to() { return out ? fk.parent() : fk.child(); }
        List<String> fromColumns() { return out ? fk.childColumns() : fk.parentColumns(); }
        List<String> toColumns() { return out ? fk.parentColumns() : fk.childColumns(); }
    }
    /** Rows plus whether the limit hid further rows. */
    public record Page(Database.QueryResult result, boolean truncated) {}
    private record Condition(String sql, List<Object> values) {}
    private static final class Table {
        final TableId id; final String type;
        final Map<String, Col> columns = new LinkedHashMap<>();
        List<String> primaryKey = List.of();
        Table(TableId id, String type) { this.id = id; this.type = type; }
    }

    private static final Set<String> KINDS = Set.of("TABLE", "BASE TABLE", "VIEW", "PARTITIONED TABLE", "MATERIALIZED VIEW", "FOREIGN TABLE");
    private static final String WHERE_HELP = "--where takes COLUMN=VALUE, !=, <, <=, >, >=, ~ (LIKE) or 'COLUMN is [not] null'";
    private static final Pattern NULL_TEST = Pattern.compile("(?i)^\\s*(\\S+)\\s+is\\s+(not\\s+)?null\\s*$");
    private static final Pattern COMPARISON = Pattern.compile("(?s)^\\s*([^=!<>~]+?)\\s*(!=|>=|<=|=|>|<|~)(.*)$");

    private final Database database;
    private final String product;
    private final String quote;
    private final String currentSchema;
    private final Map<TableId, Table> tables = new TreeMap<>();
    private final List<Fk> foreignKeys = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    public Navigator(Database database) {
        this.database = database;
        try {
            DatabaseMetaData metadata = database.connection().getMetaData();
            product = metadata.getDatabaseProductName().toLowerCase(Locale.ROOT);
            String q = metadata.getIdentifierQuoteString();
            quote = q == null || q.isBlank() ? "\"" : q;
            String schema = null;
            try { schema = database.connection().getSchema(); } catch (SQLException ignored) { /* Optional driver feature. */ }
            currentSchema = schema;
            loadTables(metadata);
            loadColumns(metadata);
            loadKeys(metadata);
        } catch (SQLException e) { throw DatabaseException.from(e); }
    }

    private boolean postgres() { return product.contains("postgresql"); }
    private boolean sqlServer() { return product.contains("sql server"); }

    // ---- schema loading

    private void loadTables(DatabaseMetaData metadata) throws SQLException {
        try (ResultSet rs = metadata.getTables(database.connection().getCatalog(), null, "%", null)) {
            while (rs.next()) {
                TableId id = new TableId(rs.getString("TABLE_SCHEM"), rs.getString("TABLE_NAME"));
                String type = rs.getString("TABLE_TYPE");
                if (type == null || !KINDS.contains(type.toUpperCase(Locale.ROOT)) || system(id)) continue;
                tables.put(id, new Table(id, type.equalsIgnoreCase("BASE TABLE") ? "TABLE" : type.toUpperCase(Locale.ROOT)));
            }
        }
    }

    private boolean system(TableId id) {
        if (database.isSqlite() && id.name().startsWith("sqlite_")) return true;
        if (id.schema() == null) return false;
        String schema = id.schema().toUpperCase(Locale.ROOT);
        return schema.equals("INFORMATION_SCHEMA") || schema.equals("SYS") || schema.startsWith("PG_");
    }

    private void loadColumns(DatabaseMetaData metadata) throws SQLException {
        try (ResultSet rs = metadata.getColumns(database.connection().getCatalog(), null, "%", "%")) {
            while (rs.next()) {
                Table table = tables.get(new TableId(rs.getString("TABLE_SCHEM"), rs.getString("TABLE_NAME")));
                if (table == null) continue;
                String defaultValue = rs.getString("COLUMN_DEF"); // Read first: some drivers stream this column.
                int size = rs.getInt("COLUMN_SIZE");
                Integer width = rs.wasNull() ? null : size;
                Col column = new Col(rs.getString("COLUMN_NAME"), rs.getInt("DATA_TYPE"), rs.getString("TYPE_NAME"),
                        width, rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls, defaultValue);
                table.columns.put(column.name(), column);
            }
        }
    }

    private void loadKeys(DatabaseMetaData metadata) throws SQLException {
        String catalog = database.connection().getCatalog();
        if (postgres()) {
            // pgjdbc treats a null table as "every table": two catalog queries instead of two per table.
            try (ResultSet rs = metadata.getPrimaryKeys(catalog, null, null)) { readPrimaryKeys(rs); }
            try (ResultSet rs = metadata.getImportedKeys(catalog, null, null)) { readForeignKeys(rs); }
        } else for (Table table : tables.values()) {
            if (table.type.contains("VIEW")) continue;
            try (ResultSet rs = metadata.getPrimaryKeys(catalog, table.id.schema(), table.id.name())) { readPrimaryKeys(rs); }
        }
        if (database.isSqlite()) for (Table table : tables.values()) readSqliteForeignKeys(table);
        else if (!postgres()) for (Table table : tables.values()) {
            if (table.type.contains("VIEW")) continue;
            try (ResultSet rs = metadata.getImportedKeys(catalog, table.id.schema(), table.id.name())) { readForeignKeys(rs); }
        }
        foreignKeys.sort(Comparator.comparing(Fk::child).thenComparing(Fk::name));
    }

    private void readPrimaryKeys(ResultSet rs) throws SQLException {
        Map<TableId, TreeMap<Integer, String>> found = new LinkedHashMap<>();
        while (rs.next()) found.computeIfAbsent(new TableId(rs.getString("TABLE_SCHEM"), rs.getString("TABLE_NAME")), k -> new TreeMap<>())
                .put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
        found.forEach((id, columns) -> { Table table = tables.get(id); if (table != null) table.primaryKey = List.copyOf(columns.values()); });
    }

    private void readForeignKeys(ResultSet rs) throws SQLException {
        // Group by constraint; KEY_SEQ orders the columns of composite keys.
        Map<List<Object>, TreeMap<Integer, String[]>> found = new LinkedHashMap<>();
        int unnamed = 0;
        while (rs.next()) {
            TableId parent = new TableId(rs.getString("PKTABLE_SCHEM"), rs.getString("PKTABLE_NAME"));
            TableId child = new TableId(rs.getString("FKTABLE_SCHEM"), rs.getString("FKTABLE_NAME"));
            int sequence = rs.getInt("KEY_SEQ");
            String name = rs.getString("FK_NAME");
            if (name == null || name.isEmpty()) { if (sequence <= 1) unnamed++; name = "fk" + unnamed; }
            found.computeIfAbsent(List.of(child, name, parent), k -> new TreeMap<>())
                    .put(sequence, new String[]{rs.getString("FKCOLUMN_NAME"), rs.getString("PKCOLUMN_NAME")});
        }
        found.forEach((key, columns) -> addForeignKey((String) key.get(1), (TableId) key.get(0), (TableId) key.get(2), columns));
    }

    private void readSqliteForeignKeys(Table table) {
        // The pragma is the only source that keeps the constraint id needed to group composite keys.
        Map<Integer, TreeMap<Integer, String[]>> found = new TreeMap<>();
        Map<Integer, String> parents = new LinkedHashMap<>();
        for (List<Object> row : database.query("SELECT id, seq, \"table\", \"from\", \"to\" FROM pragma_foreign_key_list('" + table.id.name().replace("'", "''") + "')").rows()) {
            int id = ((Number) row.get(0)).intValue();
            parents.put(id, String.valueOf(row.get(2)));
            found.computeIfAbsent(id, k -> new TreeMap<>()).put(((Number) row.get(1)).intValue(),
                    new String[]{String.valueOf(row.get(3)), row.get(4) == null ? null : String.valueOf(row.get(4))});
        }
        found.forEach((id, columns) -> {
            Table parent = tables.values().stream().filter(t -> t.id.name().equalsIgnoreCase(parents.get(id))).findFirst().orElse(null);
            if (parent == null) return;
            int position = 0;
            // "REFERENCES parent" without columns means the parent's primary key.
            for (String[] pair : columns.values()) { if (pair[1] == null && position < parent.primaryKey.size()) pair[1] = parent.primaryKey.get(position); position++; }
            addForeignKey("fk" + id, table.id, parent.id, columns);
        });
    }

    private void addForeignKey(String name, TableId child, TableId parent, TreeMap<Integer, String[]> columns) {
        if (!tables.containsKey(child) || !tables.containsKey(parent)) return;
        if (columns.values().stream().anyMatch(pair -> pair[0] == null || pair[1] == null)) return;
        foreignKeys.add(new Fk(name, child, columns.values().stream().map(p -> p[0]).toList(), parent, columns.values().stream().map(p -> p[1]).toList()));
    }

    // ---- name resolution

    /** Accepts TABLE or SCHEMA.TABLE; exact case wins, then a unique case-insensitive match. */
    public TableId resolve(String name) {
        List<TableId> matches = matches(name, false);
        if (matches.isEmpty()) matches = matches(name, true);
        if (matches.size() > 1) {
            List<TableId> current = matches.stream().filter(id -> currentSchema != null && currentSchema.equals(id.schema())).toList();
            if (current.size() == 1) matches = current;
        }
        if (matches.isEmpty()) throw new IllegalArgumentException("no such table: " + name + " (try: db find " + name + ")");
        if (matches.size() > 1) throw new IllegalArgumentException("ambiguous table " + name + ": " + matches);
        return matches.get(0);
    }
    private List<TableId> matches(String name, boolean ignoreCase) {
        return tables.keySet().stream().filter(id -> same(id.name(), name, ignoreCase) || same(id.toString(), name, ignoreCase)).toList();
    }
    private static boolean same(String a, String b, boolean ignoreCase) { return ignoreCase ? a.equalsIgnoreCase(b) : a.equals(b); }

    private Col column(TableId id, String name) {
        Map<String, Col> columns = tables.get(id).columns;
        Col exact = columns.get(name);
        if (exact != null) return exact;
        List<Col> found = columns.values().stream().filter(c -> c.name().equalsIgnoreCase(name)).toList();
        if (found.size() != 1) throw new IllegalArgumentException("no such column: " + id + "." + name);
        return found.get(0);
    }

    // ---- commands

    /** Problems that left a figure unknown without failing the command. */
    public List<String> warnings() { return List.copyOf(warnings); }

    /** Tables with row counts, sizes and foreign-key degree. Unknown figures are null, never zero. */
    public Database.QueryResult tables(String schema, String like, String kind, boolean exact, String sort) {
        Map<TableId, Object[]> statistics = statistics();
        List<List<Object>> rows = new ArrayList<>();
        for (Table table : tables.values()) {
            if (schema != null && !schema.equalsIgnoreCase(table.id.schema())) continue;
            if (like != null && !contains(table.id.name(), like)) continue;
            if (kind != null && table.type.contains("VIEW") != kind.equals("view")) continue;
            Object[] figures = statistics.getOrDefault(table.id, new Object[]{null, null});
            Object count = exact ? count(table.id) : figures[0];
            long out = foreignKeys.stream().filter(fk -> fk.child().equals(table.id)).count();
            long in = foreignKeys.stream().filter(fk -> fk.parent().equals(table.id)).count();
            rows.add(Arrays.asList(table.id.schema(), table.id.name(), table.type, count, figures[1], (long) table.columns.size(), out, in));
        }
        int key = switch (sort) {
            case "name" -> -1; case "rows" -> 3; case "bytes" -> 4; case "refs" -> 7;
            default -> throw new IllegalArgumentException("--sort must be name, rows, bytes or refs");
        };
        if (key >= 0) rows.sort(Comparator.comparingLong((List<Object> row) -> row.get(key) instanceof Number n ? n.longValue() : -1).reversed());
        return new Database.QueryResult(List.of("schema", "table", "type", exact ? "rows" : "rows_estimate", "bytes", "columns", "fk_out", "fk_in"), rows, -1);
    }

    private Object count(TableId id) {
        // A broken view must not hide the counts of everything else.
        try { return database.query("SELECT COUNT(*) FROM " + quoted(id)).rows().get(0).get(0); }
        catch (DatabaseException e) { warnings.add("cannot count " + id + ": " + e.getMessage()); return null; }
    }

    private Map<TableId, Object[]> statistics() {
        String sql;
        if (postgres()) sql = """
                SELECT n.nspname, c.relname, CASE WHEN c.reltuples < 0 THEN NULL ELSE c.reltuples::bigint END,
                       CASE WHEN c.relkind = 'p' THEN (SELECT sum(pg_total_relation_size(relid))::bigint FROM pg_partition_tree(c.oid))
                            ELSE pg_total_relation_size(c.oid) END
                FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE c.relkind IN ('r', 'p', 'm') AND n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema'""";
        else if (sqlServer()) sql = """
                SELECT s.name, t.name, SUM(CASE WHEN p.index_id IN (0, 1) AND a.type = 1 THEN p.rows ELSE 0 END), SUM(a.total_pages) * 8192
                FROM sys.tables t JOIN sys.schemas s ON s.schema_id = t.schema_id
                JOIN sys.partitions p ON p.object_id = t.object_id JOIN sys.allocation_units a ON a.container_id = p.partition_id
                GROUP BY s.name, t.name""";
        else if (product.contains("h2")) sql = """
                SELECT TABLE_SCHEMA, TABLE_NAME, ROW_COUNT_ESTIMATE, NULL FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_TYPE = 'BASE TABLE'""";
        else if (product.contains("duckdb")) sql = "SELECT schema_name, table_name, estimated_size, NULL FROM duckdb_tables()";
        else return Map.of();
        Map<TableId, Object[]> found = new LinkedHashMap<>();
        for (List<Object> row : database.query(sql).rows())
            found.put(new TableId(String.valueOf(row.get(0)), String.valueOf(row.get(1))), new Object[]{row.get(2), row.get(3)});
        return found;
    }

    public Database.QueryResult describe(TableId id) {
        Table table = tables.get(id);
        List<List<Object>> rows = new ArrayList<>();
        for (Col column : table.columns.values()) {
            int position = table.primaryKey.indexOf(column.name());
            List<String> references = new ArrayList<>();
            for (Fk fk : foreignKeys) if (fk.child().equals(id)) {
                int i = fk.childColumns().indexOf(column.name());
                if (i >= 0) references.add(fk.parent() + "." + fk.parentColumns().get(i) + " (" + fk.name() + ")");
            }
            rows.add(Arrays.asList(column.name(), column.typeName(), column.size(), column.nullable(),
                    position < 0 ? null : position + 1, references.isEmpty() ? null : String.join(", ", references)));
        }
        return new Database.QueryResult(List.of("column", "type", "size", "nullable", "pk", "references"), rows, -1);
    }

    public Page head(TableId id, List<String> where, String order, int limit) {
        Condition condition = condition(id, "t", where);
        return select(id, condition, order, limit);
    }

    /** Foreign keys touching a table: out = this table holds the key, in = another table points here. */
    public Database.QueryResult refs(TableId id) {
        List<List<Object>> rows = new ArrayList<>();
        for (Hop hop : hops(id)) rows.add(hopRow(hop));
        return new Database.QueryResult(List.of("direction", "fk", "columns", "table", "table_columns"), rows, -1);
    }
    private static List<Object> hopRow(Hop hop) {
        return Arrays.asList(hop.out() ? "out" : "in", hop.fk().name(), String.join(",", hop.fromColumns()), hop.to().toString(), String.join(",", hop.toColumns()));
    }
    private List<Hop> hops(TableId id) {
        List<Hop> hops = new ArrayList<>();
        for (Fk fk : foreignKeys) if (fk.child().equals(id)) hops.add(new Hop(fk, true));
        for (Fk fk : foreignKeys) if (fk.parent().equals(id)) hops.add(new Hop(fk, false));
        return hops;
    }

    /** For the selected rows, how many rows each foreign key leads to. */
    public Database.QueryResult related(TableId id, List<String> where, boolean all) {
        List<List<Object>> rows = new ArrayList<>();
        for (Hop hop : hops(id)) {
            Condition condition = reach(id, where, List.of(hop));
            Object count = database.query("SELECT COUNT(*) FROM " + quoted(hop.to()) + " t WHERE " + condition.sql(), condition.values(), 1).rows().get(0).get(0);
            if (!all && ((Number) count).longValue() == 0) continue;
            List<Object> row = new ArrayList<>(hopRow(hop)); row.add(count); rows.add(row);
        }
        return new Database.QueryResult(List.of("direction", "fk", "columns", "table", "table_columns", "rows"), rows, -1);
    }

    /** Rows of the last table in the chain that are reachable from the selected rows. */
    public Page follow(TableId start, List<String> where, List<String> chain, String order, int limit) {
        List<Hop> hops = new ArrayList<>();
        TableId at = start;
        for (String step : chain) { Hop hop = hop(at, step); hops.add(hop); at = hop.to(); }
        return select(at, reach(start, where, hops), order, limit);
    }

    /** Step syntax: TABLE, TABLE:FK or TABLE:FK:out|in. */
    private Hop hop(TableId from, String step) {
        String[] parts = step.split(":", -1);
        if (parts.length > 3 || parts[0].isBlank()) throw new IllegalArgumentException("--to steps are TABLE, TABLE:FK or TABLE:FK:out|in");
        TableId to = resolve(parts[0]);
        if (parts.length == 3 && !Set.of("in", "out").contains(parts[2])) throw new IllegalArgumentException("foreign key direction must be out or in");
        List<Hop> candidates = hops(from).stream().filter(h -> h.to().equals(to))
                .filter(h -> parts.length < 2 || h.fk().name().equalsIgnoreCase(parts[1]))
                .filter(h -> parts.length < 3 || h.out() == parts[2].equals("out")).toList();
        if (candidates.isEmpty()) throw new IllegalArgumentException("no foreign key connects " + from + " and " + step + route(from, to));
        if (candidates.size() > 1) throw new IllegalArgumentException("several foreign keys connect " + from + " and " + to + "; choose one of: "
                + String.join(" ", candidates.stream().map(h -> parts[0] + ":" + h.fk().name() + ":" + (h.out() ? "out" : "in") + "(" + String.join(",", h.fk().childColumns()) + ")").toList()));
        return candidates.get(0);
    }

    /** What to try when two tables are not directly connected: the tables of the shortest path, or of each if there are several. */
    private String route(TableId from, TableId to) {
        if (from.equals(to)) return "";
        Set<String> routes = new LinkedHashSet<>();
        for (List<Hop> path : shortest(from, Set.of(to), edges(List.of()), 50))
            routes.add(String.join(",", path.stream().map(hop -> hop.to().toString()).toList()));
        if (routes.isEmpty()) return ", directly or through other tables";
        return " directly; try these steps:" + String.join("", routes.stream().limit(10).map(route -> "\n  --to " + route).toList())
                + (routes.size() > 10 ? "\n  and more; see: db path " + from + " " + to : "");
    }

    /** Nested EXISTS from the destination (alias t) back to the filtered starting rows; no duplicates. */
    private Condition reach(TableId start, List<String> where, List<Hop> hops) {
        Condition inner = condition(start, "s0", where);
        String sql = inner.sql();
        for (int i = 0; i < hops.size(); i++) {
            Hop hop = hops.get(i);
            String near = "s" + i, far = i == hops.size() - 1 ? "t" : "s" + (i + 1);
            sql = "EXISTS (SELECT 1 FROM " + quoted(hop.from()) + " " + near + " WHERE " + join(hop, near, far) + (sql.isEmpty() ? "" : " AND " + sql) + ")";
        }
        return new Condition(sql, inner.values());
    }
    private String join(Hop hop, String from, String to) {
        List<String> terms = new ArrayList<>();
        for (int i = 0; i < hop.fromColumns().size(); i++)
            terms.add(from + "." + quoted(hop.fromColumns().get(i)) + " = " + to + "." + quoted(hop.toColumns().get(i)));
        return String.join(" AND ", terms);
    }

    /** Every shortest foreign-key path between two tables, up to {@code limit}, with a ready-to-run join. */
    public Page path(TableId from, TableId to, List<String> avoid, int limit) {
        if (from.equals(to)) throw new IllegalArgumentException("path needs two different tables");
        List<List<Hop>> paths = shortest(from, Set.of(to), edges(avoid), limit + 1);
        boolean truncated = paths.size() > limit;
        List<List<Object>> rows = new ArrayList<>();
        for (List<Hop> path : paths.subList(0, Math.min(limit, paths.size()))) {
            StringBuilder steps = new StringBuilder(from.toString()), sql = new StringBuilder("SELECT * FROM " + quoted(from) + " s0");
            for (int i = 0; i < path.size(); i++) {
                Hop hop = path.get(i);
                steps.append(hop.out() ? " -> " : " <- ").append(hop.to()).append(" [").append(hop.fk().name()).append(": ").append(String.join(",", hop.fk().childColumns())).append(']');
                sql.append(" JOIN ").append(quoted(hop.to())).append(" s").append(i + 1).append(" ON ").append(join(hop, "s" + i, "s" + (i + 1)));
            }
            rows.add(List.of((long) path.size(), steps.toString(), sql.toString()));
        }
        return new Page(new Database.QueryResult(List.of("hops", "path", "sql"), rows, -1), truncated);
    }
    /** Joinable foreign keys by table, without self references and anything named in {@code avoid}. */
    private Map<TableId, List<Hop>> edges(List<String> avoid) {
        Set<String> unused = new LinkedHashSet<>(avoid);
        Map<TableId, List<Hop>> edges = new LinkedHashMap<>();
        for (Fk fk : foreignKeys) {
            boolean skip = false;
            for (String name : avoid) if (fk.name().equalsIgnoreCase(name) || fk.childColumns().stream().anyMatch(name::equalsIgnoreCase)
                    || matches(name, true).stream().anyMatch(id -> id.equals(fk.child()) || id.equals(fk.parent()))) { skip = true; unused.remove(name); }
            if (skip || fk.child().equals(fk.parent())) continue;
            edges.computeIfAbsent(fk.child(), k -> new ArrayList<>()).add(new Hop(fk, true));
            edges.computeIfAbsent(fk.parent(), k -> new ArrayList<>()).add(new Hop(fk, false));
        }
        if (!unused.isEmpty()) throw new IllegalArgumentException("--avoid matches no foreign key, key column or table: " + String.join(", ", unused));
        return edges;
    }

    /** Every shortest path from one table to the nearest of several, up to {@code limit}. */
    private static List<List<Hop>> shortest(TableId from, Set<TableId> targets, Map<TableId, List<Hop>> edges, int limit) {
        // Distances to the nearest target, then walk only edges that get strictly closer.
        Map<TableId, Integer> distance = new LinkedHashMap<>();
        ArrayDeque<TableId> queue = new ArrayDeque<>(targets);
        targets.forEach(id -> distance.put(id, 0));
        while (!queue.isEmpty()) {
            TableId at = queue.remove();
            for (Hop hop : edges.getOrDefault(at, List.of())) if (distance.putIfAbsent(hop.to(), distance.get(at) + 1) == null) queue.add(hop.to());
        }
        List<List<Hop>> paths = new ArrayList<>();
        if (distance.containsKey(from)) walk(from, distance, edges, new ArrayList<>(), paths, limit);
        return paths;
    }
    private static void walk(TableId at, Map<TableId, Integer> distance, Map<TableId, List<Hop>> edges, List<Hop> path, List<List<Hop>> paths, int limit) {
        if (distance.get(at) == 0) { paths.add(List.copyOf(path)); return; }
        for (Hop hop : edges.getOrDefault(at, List.of())) {
            if (paths.size() >= limit) return;
            if (distance.get(hop.to()) != distance.get(at) - 1) continue;
            path.add(hop); walk(hop.to(), distance, edges, path, paths, limit); path.remove(path.size() - 1);
        }
    }

    /** Tables and columns whose name contains the text, ignoring case. */
    public Database.QueryResult find(String text) {
        List<List<Object>> rows = new ArrayList<>();
        for (Table table : tables.values()) {
            if (contains(table.id.name(), text)) rows.add(Arrays.asList(table.id.schema(), table.id.name(), null, table.type));
            for (Col column : table.columns.values()) if (contains(column.name(), text)) rows.add(Arrays.asList(table.id.schema(), table.id.name(), column.name(), column.typeName()));
        }
        return new Database.QueryResult(List.of("schema", "table", "column", "type"), rows, -1);
    }

    /** Full-scan column profile. Figures a type cannot provide are null. */
    public Database.QueryResult profile(TableId id, List<String> where) {
        List<Col> columns = List.copyOf(tables.get(id).columns.values());
        List<String> terms = new ArrayList<>(List.of("COUNT(*)"));
        for (Col column : columns) {
            String name = "t." + quoted(column.name());
            boolean ordered = numeric(column.jdbcType()) || character(column.jdbcType()) || temporal(column.jdbcType());
            terms.add("COUNT(" + name + ")");
            terms.add(ordered || flag(column.jdbcType()) ? "COUNT(DISTINCT " + name + ")" : "NULL");
            terms.add(ordered ? "MIN(" + name + ")" : "NULL");
            terms.add(ordered ? "MAX(" + name + ")" : "NULL");
        }
        for (int i = 0; i < terms.size(); i++) terms.set(i, terms.get(i) + " AS c" + i);
        Condition condition = condition(id, "t", where);
        List<Object> figures = database.query("SELECT " + String.join(", ", terms) + " FROM " + quoted(id) + " t"
                + (condition.sql().isEmpty() ? "" : " WHERE " + condition.sql()), condition.values(), 1).rows().get(0);
        long total = ((Number) figures.get(0)).longValue();
        List<List<Object>> rows = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            int at = 1 + i * 4;
            rows.add(Arrays.asList(columns.get(i).name(), columns.get(i).typeName(), total, total - ((Number) figures.get(at)).longValue(),
                    figures.get(at + 1), figures.get(at + 2), figures.get(at + 3)));
        }
        return new Database.QueryResult(List.of("column", "type", "rows", "nulls", "distinct", "min", "max"), rows, -1);
    }

    /** Foreign keys as edges: the whole schema, or tables within {@code depth} hops of one table. */
    public Database.QueryResult graph(TableId center, int depth) {
        Set<TableId> kept = new LinkedHashSet<>();
        if (center != null) {
            kept.add(center);
            Set<TableId> edge = Set.of(center);
            for (int i = 0; i < depth; i++) {
                Set<TableId> next = new LinkedHashSet<>();
                for (TableId id : edge) for (Hop hop : hops(id)) if (kept.add(hop.to())) next.add(hop.to());
                edge = next;
            }
        }
        List<List<Object>> rows = new ArrayList<>();
        for (Fk fk : foreignKeys) if (center == null || kept.contains(fk.child()) && kept.contains(fk.parent()))
            rows.add(List.of(fk.child().toString(), String.join(",", fk.childColumns()), fk.parent().toString(), String.join(",", fk.parentColumns()), fk.name()));
        return new Database.QueryResult(List.of("child", "child_columns", "parent", "parent_columns", "fk"), rows, -1);
    }

    public static String mermaid(Database.QueryResult graph) {
        StringBuilder out = new StringBuilder("erDiagram\n");
        for (List<Object> row : graph.rows())
            out.append("    ").append(entity(row.get(2))).append(" ||--o{ ").append(entity(row.get(0))).append(" : \"").append(String.valueOf(row.get(1)).replace("\"", "'")).append("\"\n");
        return out.toString();
    }
    private static String entity(Object name) { return "\"" + String.valueOf(name).replace("\"", "'") + "\""; }

    // ---- join: tables and fields wanted, given tables and fields known

    /** Rows, the joins that were chosen, and the statement with its values written out. */
    public record Joined(Page page, List<String> joins, String sql) {}
    private record Field(TableId table, Col column) {}

    /**
     * Joins the wanted tables to the tables named in the conditions along the shortest foreign key paths.
     * Returns the wanted fields, every field of the condition tables and the key fields along the path;
     * {@code brief} keeps only the wanted and condition fields. Equally short paths are an error, never a guess.
     */
    public Joined join(List<String> wanted, List<String> where, List<String> via, List<String> avoid, String order, boolean brief, int limit, boolean execute) {
        Set<Field> fields = new LinkedHashSet<>();
        Set<TableId> needed = new LinkedHashSet<>();
        for (String item : wanted) {
            List<Field> selected = fields(item);
            fields.addAll(selected); needed.add(selected.get(0).table());
        }
        List<Field> conditionFields = new ArrayList<>();
        List<String> conditionTexts = new ArrayList<>();
        for (String text : where) {
            Matcher test = NULL_TEST.matcher(text), comparison = COMPARISON.matcher(text);
            String name = test.matches() ? test.group(1) : comparison.matches() ? comparison.group(1) : null;
            if (name == null) throw new IllegalArgumentException(WHERE_HELP);
            Field field = field(name);
            conditionFields.add(field);
            conditionTexts.add(text.strip().substring(name.length()));
            needed.add(field.table());
        }
        Field sort = order == null ? null : field(order.startsWith("-") ? order.substring(1) : order);
        if (sort != null) needed.add(sort.table());

        List<Hop> tree = connect(needed, via, avoid);
        Map<TableId, String> aliases = new LinkedHashMap<>();
        TableId root = tree.isEmpty() ? needed.iterator().next() : tree.get(0).from();
        aliases.put(root, "s0");
        StringBuilder from = new StringBuilder(quoted(root) + " s0");
        List<String> joins = new ArrayList<>();
        for (Hop hop : tree) {
            aliases.put(hop.to(), "s" + aliases.size());
            from.append(" JOIN ").append(quoted(hop.to())).append(' ').append(aliases.get(hop.to())).append(" ON ").append(join(hop, aliases.get(hop.from()), aliases.get(hop.to())));
            joins.add(hop.from() + (hop.out() ? " -> " : " <- ") + hop.to() + " [" + hop.fk().name() + ": " + String.join(",", hop.fk().childColumns()) + "]");
        }

        if (brief) fields.addAll(conditionFields);
        else {
            for (Field field : conditionFields) for (Col column : tables.get(field.table()).columns.values()) fields.add(new Field(field.table(), column));
            for (Hop hop : tree) {
                for (String name : hop.fromColumns()) fields.add(new Field(hop.from(), column(hop.from(), name)));
                for (String name : hop.toColumns()) fields.add(new Field(hop.to(), column(hop.to(), name)));
            }
        }
        // Schema names appear in labels only when two joined tables share a name.
        boolean qualify = aliases.keySet().stream().map(TableId::name).distinct().count() < aliases.size();
        List<String> labels = new ArrayList<>(), columns = new ArrayList<>();
        for (Field field : fields) {
            String label = (qualify ? field.table().toString() : field.table().name()) + "." + field.column().name();
            labels.add(label);
            columns.add(aliases.get(field.table()) + "." + quoted(field.column().name()) + " AS " + quoted(label));
        }
        List<String> terms = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < where.size(); i++) {
            Field field = conditionFields.get(i);
            Condition condition = condition(field.table(), aliases.get(field.table()), List.of(field.column().name() + conditionTexts.get(i)));
            terms.add(condition.sql()); values.addAll(condition.values());
        }
        String body = String.join(", ", columns) + " FROM " + from + (terms.isEmpty() ? "" : " WHERE " + String.join(" AND ", terms))
                + (sort == null ? "" : " ORDER BY " + aliases.get(sort.table()) + "." + quoted(sort.column().name()) + (order.startsWith("-") ? " DESC" : ""));
        String shown = inline(limited(body, limit), values);
        if (!execute) return new Joined(null, joins, shown);
        Page page = page(limited(body, limit + 1), values, limit);
        return new Joined(new Page(new Database.QueryResult(labels, page.result().rows(), -1), page.truncated()), joins, shown);
    }

    /** TABLE, SCHEMA.TABLE, TABLE.COLUMN or SCHEMA.TABLE.COLUMN; a table means all of its columns. */
    private List<Field> fields(String item) {
        if (!matches(item, true).isEmpty() || item.indexOf('.') < 0) {
            TableId id = resolve(item);
            return tables.get(id).columns.values().stream().map(column -> new Field(id, column)).toList();
        }
        return List.of(field(item));
    }
    private Field field(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 1) throw new IllegalArgumentException("write the field as TABLE.COLUMN: " + name);
        TableId id = resolve(name.substring(0, dot));
        return new Field(id, column(id, name.substring(dot + 1)));
    }

    /** A join tree over the needed tables, ordered so that each hop starts at a table already joined. */
    private List<Hop> connect(Set<TableId> needed, List<String> via, List<String> avoid) {
        Map<TableId, List<Hop>> edges = edges(avoid);
        List<Hop> tree = new ArrayList<>();
        Set<TableId> joined = new LinkedHashSet<>();
        for (String chain : via) {
            String[] steps = chain.split(",", -1);
            if (steps.length < 2) throw new IllegalArgumentException("--via is a chain: TABLE,STEP[,STEP...]");
            TableId at = resolve(steps[0]);
            attach(at, joined, tree, edges);
            for (int i = 1; i < steps.length; i++) {
                List<Hop> hops = steps[i].contains(":") ? List.of(hop(at, steps[i])) : only(shortest(at, Set.of(resolve(steps[i])), edges, 11), at, steps[i]);
                for (Hop hop : hops) {
                    if (joined.add(hop.to())) tree.add(hop);
                    else if (tree.stream().noneMatch(used -> used.fk().equals(hop.fk()))) throw new IllegalArgumentException("--via reaches " + hop.to() + " twice; each table is joined once");
                }
                at = resolve(steps[i].split(":", 2)[0]);
            }
        }
        // Unambiguous tables first, nearest first: each one joined can settle the path of the others.
        List<TableId> remaining = new ArrayList<>(needed);
        remaining.removeAll(joined);
        if (joined.isEmpty()) attach(remaining.remove(0), joined, tree, edges);
        while (!remaining.isEmpty()) {
            TableId next = Collections.min(remaining, Comparator.comparingInt(id -> {
                List<List<Hop>> paths = shortest(id, joined, edges, 2);
                return paths.size() == 1 ? paths.get(0).size() : Integer.MAX_VALUE;
            }));
            attach(next, joined, tree, edges);
            remaining.removeAll(joined);
        }
        return tree;
    }
    private void attach(TableId id, Set<TableId> joined, List<Hop> tree, Map<TableId, List<Hop>> edges) {
        if (joined.contains(id)) return;
        if (!joined.isEmpty()) {
            List<Hop> path = new ArrayList<>(only(shortest(id, joined, edges, 11), id, String.join(" or ", joined.stream().map(TableId::toString).toList())));
            Collections.reverse(path); // Found from the new table inwards; joined from the tree outwards.
            for (Hop hop : path) { Hop outward = new Hop(hop.fk(), !hop.out()); tree.add(outward); joined.add(outward.to()); }
        }
        joined.add(id);
    }
    private static List<Hop> only(List<List<Hop>> paths, TableId from, String to) {
        if (paths.isEmpty()) throw new IllegalArgumentException("no foreign key path connects " + from + " and " + to);
        if (paths.size() == 1) return paths.get(0);
        StringBuilder message = new StringBuilder("several shortest paths connect " + from + " and " + to + "; choose one:");
        for (List<Hop> path : paths.subList(0, Math.min(10, paths.size()))) {
            message.append("\n  --via ").append(from);
            for (Hop hop : path) message.append(',').append(hop.to()).append(':').append(hop.fk().name()).append(hop.out() ? ":out" : ":in");
            message.append("   (").append(String.join("; ", path.stream().map(hop -> String.join(",", hop.fk().childColumns())).toList())).append(')');
        }
        return fail(message + (paths.size() > 10 ? "\n  and more" : "") + "\nor drop some with --avoid");
    }
    private static List<Hop> fail(String message) { throw new IllegalArgumentException(message); }

    /** Display form of a statement; execution always binds the values. */
    private static String inline(String sql, List<Object> values) {
        StringBuilder out = new StringBuilder();
        int next = 0;
        char quoting = 0;
        for (char c : sql.toCharArray()) {
            if (quoting != 0) { if (c == quoting) quoting = 0; }
            else if (c == '"' || c == '`' || c == '\'') quoting = c;
            else if (c == '?') {
                Object value = values.get(next++);
                out.append(value instanceof Number || value instanceof Boolean ? value.toString() : "'" + value.toString().replace("'", "''") + "'");
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    // ---- dump

    /**
     * The whole schema as one JSON document. Structure comes first and is ordered by name, so two dumps
     * can be compared; row counts depend on the moment and sit apart under {@code snapshot}.
     */
    public String dump(String schema, String rows) {
        List<Table> chosen = tables.values().stream().filter(t -> schema == null || schema.equalsIgnoreCase(t.id.schema())).toList();
        if (chosen.isEmpty()) throw new IllegalArgumentException(schema == null ? "the database has no tables" : "no tables in schema " + schema);
        Map<TableId, List<String>> checks = checks();
        StringBuilder out = new StringBuilder("{\n\"format\": \"lmclient.schema/1\",\n\"product\": " + ResultFormats.quote(productName()) + ",\n\"tables\": [");
        String separator = "\n";
        for (Table table : chosen) {
            out.append(separator).append("{\"table\": ").append(ResultFormats.quote(table.id.toString())).append(", \"type\": ").append(ResultFormats.quote(table.type)).append(",\n \"columns\": [");
            separator = ",\n";
            List<String> parts = new ArrayList<>();
            for (Col column : table.columns.values())
                parts.add("\n  {\"name\": " + ResultFormats.quote(column.name()) + ", \"type\": " + ResultFormats.quote(column.typeName()) + ", \"size\": " + column.size()
                        + ", \"nullable\": " + column.nullable() + (column.defaultValue() == null ? "" : ", \"default\": " + ResultFormats.quote(column.defaultValue())) + "}");
            out.append(String.join(",", parts)).append("],\n \"primary_key\": ").append(strings(table.primaryKey));
            parts.clear();
            for (Fk fk : foreignKeys) if (fk.child().equals(table.id))
                parts.add("\n  {\"name\": " + ResultFormats.quote(fk.name()) + ", \"columns\": " + strings(fk.childColumns()) + ", \"references\": " + ResultFormats.quote(fk.parent().toString()) + ", \"referenced_columns\": " + strings(fk.parentColumns()) + "}");
            out.append(",\n \"foreign_keys\": [").append(String.join(",", parts)).append("],\n \"unique\": [").append(String.join(",", unique(table)));
            out.append("],\n \"checks\": ").append(strings(checks.getOrDefault(table.id, List.of()))).append('}');
        }
        out.append("\n],\n\"snapshot\": {\"taken_at\": ").append(ResultFormats.quote(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()))
                .append(", \"row_counts\": ").append(ResultFormats.quote(rows)).append(", \"rows\": {");
        if (!rows.equals("none")) {
            Map<TableId, Object[]> estimates = rows.equals("exact") ? Map.of() : statistics();
            separator = "\n";
            for (Table table : chosen) if (!table.type.contains("VIEW")) {
                Object count = rows.equals("exact") ? count(table.id) : estimates.getOrDefault(table.id, new Object[]{null})[0];
                out.append(separator).append("  ").append(ResultFormats.quote(table.id.toString())).append(": ").append(count);
                separator = ",\n";
            }
        }
        return out.append("\n}}\n}\n").toString();
    }
    private static String strings(List<String> values) { return "[" + String.join(", ", values.stream().map(ResultFormats::quote).toList()) + "]"; }
    private String productName() {
        try { return database.connection().getMetaData().getDatabaseProductName(); }
        catch (SQLException e) { throw DatabaseException.from(e); }
    }

    /** Unique indexes other than the primary key, including those behind unique constraints. */
    private List<String> unique(Table table) {
        if (table.type.contains("VIEW")) return List.of();
        Map<String, TreeMap<Integer, String>> columns = new TreeMap<>();
        Map<String, String> filters = new LinkedHashMap<>();
        // The SQL Server driver answers getIndexInfo through the JDK's CachedRowSet, which native builds do not contain.
        if (sqlServer())
            for (List<Object> row : database.query("""
                    SELECT i.name, k.key_ordinal, c.name, i.filter_definition FROM sys.indexes i
                    JOIN sys.index_columns k ON k.object_id = i.object_id AND k.index_id = i.index_id AND k.key_ordinal > 0
                    JOIN sys.columns c ON c.object_id = k.object_id AND c.column_id = k.column_id
                    JOIN sys.objects o ON o.object_id = i.object_id JOIN sys.schemas s ON s.schema_id = o.schema_id
                    WHERE i.is_unique = 1 AND s.name = ? AND o.name = ?""", List.of(table.id.schema(), table.id.name()), 1_000_000).rows()) {
                String name = String.valueOf(row.get(0));
                columns.computeIfAbsent(name, k -> new TreeMap<>()).put(((Number) row.get(1)).intValue(), String.valueOf(row.get(2)));
                if (row.get(3) != null) filters.put(name, String.valueOf(row.get(3)));
            }
        else try (ResultSet rs = database.connection().getMetaData().getIndexInfo(database.connection().getCatalog(), table.id.schema(), table.id.name(), true, true)) {
            while (rs.next()) {
                String name = rs.getString("INDEX_NAME"), column = rs.getString("COLUMN_NAME");
                if (name == null || column == null || rs.getBoolean("NON_UNIQUE")) continue;
                columns.computeIfAbsent(name, k -> new TreeMap<>()).put(rs.getInt("ORDINAL_POSITION"), column);
                String filter = rs.getString("FILTER_CONDITION");
                if (filter != null && !filter.isBlank()) filters.put(name, filter);
            }
        } catch (SQLException e) { warnings.add("cannot read unique indexes of " + table.id); return List.of(); }
        if (product.contains("duckdb")) // The driver lists explicit unique indexes only, not constraints.
            for (List<Object> row : database.query("SELECT constraint_index, unnest(constraint_column_names) FROM duckdb_constraints()"
                    + " WHERE constraint_type = 'UNIQUE' AND database_name = current_database() AND schema_name = ? AND table_name = ?", List.of(table.id.schema(), table.id.name()), 1_000_000).rows()) {
                TreeMap<Integer, String> parts = columns.computeIfAbsent("unique_" + row.get(0), k -> new TreeMap<>());
                parts.put(parts.size() + 1, String.valueOf(row.get(1)));
            }
        List<String> found = new ArrayList<>();
        columns.forEach((name, parts) -> {
            List<String> names = List.copyOf(parts.values());
            if (!names.equals(table.primaryKey) || filters.containsKey(name))
                found.add("\n  {\"name\": " + ResultFormats.quote(name) + ", \"columns\": " + strings(names) + (filters.containsKey(name) ? ", \"where\": " + ResultFormats.quote(filters.get(name)) : "") + "}");
        });
        return found;
    }

    private Map<TableId, List<String>> checks() {
        String sql;
        if (postgres()) sql = """
                SELECT n.nspname, c.relname, pg_get_constraintdef(k.oid) FROM pg_constraint k JOIN pg_class c ON c.oid = k.conrelid
                JOIN pg_namespace n ON n.oid = c.relnamespace WHERE k.contype = 'c' ORDER BY 1, 2, k.conname""";
        else if (sqlServer()) sql = """
                SELECT s.name, t.name, k.definition FROM sys.check_constraints k JOIN sys.tables t ON t.object_id = k.parent_object_id
                JOIN sys.schemas s ON s.schema_id = t.schema_id ORDER BY 1, 2, k.name""";
        else if (product.contains("h2")) sql = """
                SELECT t.TABLE_SCHEMA, t.TABLE_NAME, k.CHECK_CLAUSE FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS k JOIN INFORMATION_SCHEMA.TABLE_CONSTRAINTS t
                ON t.CONSTRAINT_SCHEMA = k.CONSTRAINT_SCHEMA AND t.CONSTRAINT_NAME = k.CONSTRAINT_NAME ORDER BY 1, 2, k.CONSTRAINT_NAME""";
        else if (product.contains("duckdb")) sql = """
                SELECT schema_name, table_name, constraint_text FROM duckdb_constraints() WHERE constraint_type = 'CHECK' AND database_name = current_database() ORDER BY 1, 2, constraint_index""";
        else { warnings.add("this engine does not report check constraints; the dump leaves them empty"); return Map.of(); }
        Map<TableId, List<String>> found = new LinkedHashMap<>();
        for (List<Object> row : database.query(sql).rows())
            found.computeIfAbsent(new TableId(String.valueOf(row.get(0)), String.valueOf(row.get(1))), k -> new ArrayList<>()).add(String.valueOf(row.get(2)));
        return found;
    }

    // ---- SQL generation

    private Page select(TableId id, Condition condition, String order, int limit) {
        String orderBy = "";
        if (order != null) {
            boolean descending = order.startsWith("-");
            orderBy = " ORDER BY t." + quoted(column(id, descending ? order.substring(1) : order).name()) + (descending ? " DESC" : "");
        }
        String body = "t.* FROM " + quoted(id) + " t" + (condition.sql().isEmpty() ? "" : " WHERE " + condition.sql()) + orderBy;
        return page(limited(body, limit + 1), condition.values(), limit);
    }
    private String limited(String body, int rows) {
        return sqlServer() ? "SELECT TOP (" + rows + ") " + body : "SELECT " + body + " LIMIT " + rows;
    }
    /** Expects a statement that fetches one extra row, which tells truncation apart from an exact fit. */
    private Page page(String sql, List<Object> values, int limit) {
        Database.QueryResult result = database.query(sql, values, limit + 1);
        boolean truncated = result.rows().size() > limit;
        return new Page(truncated ? new Database.QueryResult(result.columns(), result.rows().subList(0, limit), -1) : result, truncated);
    }

    private Condition condition(TableId id, String alias, List<String> where) {
        List<String> terms = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (String text : where) {
            Matcher test = NULL_TEST.matcher(text);
            if (test.matches()) {
                terms.add(alias + "." + quoted(column(id, test.group(1)).name()) + (test.group(2) == null ? " IS NULL" : " IS NOT NULL"));
                continue;
            }
            Matcher comparison = COMPARISON.matcher(text);
            if (!comparison.matches()) throw new IllegalArgumentException(WHERE_HELP);
            Col column = column(id, comparison.group(1));
            String operator = comparison.group(2), value = comparison.group(3);
            String name = alias + "." + quoted(column.name());
            if (operator.equals("~")) {
                terms.add("CAST(" + name + " AS VARCHAR" + (sqlServer() ? "(4000)" : "") + ") LIKE ?"); values.add(value);
            } else {
                Object bound = convert(column, value);
                boolean cast = bound instanceof String && !character(column.jdbcType()) && !database.isSqlite();
                terms.add(name + " " + (operator.equals("!=") ? "<>" : operator) + (cast ? " CAST(? AS " + column.typeName() + ")" : " ?")); values.add(bound);
            }
        }
        return new Condition(String.join(" AND ", terms), values);
    }

    private static Object convert(Col column, String value) {
        try {
            return switch (column.jdbcType()) {
                case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> Long.valueOf(value.strip());
                case Types.DECIMAL, Types.NUMERIC -> new BigDecimal(value.strip());
                case Types.FLOAT, Types.REAL, Types.DOUBLE -> Double.valueOf(value.strip());
                case Types.BIT, Types.BOOLEAN -> switch (value.strip().toLowerCase(Locale.ROOT)) {
                    case "true", "t", "1" -> true;
                    case "false", "f", "0" -> false;
                    default -> throw new NumberFormatException();
                };
                default -> value;
            };
        } catch (NumberFormatException e) { throw new IllegalArgumentException("value for " + column.name() + " is not a valid " + column.typeName()); }
    }

    private static boolean numeric(int type) { return List.of(Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.DECIMAL, Types.NUMERIC, Types.FLOAT, Types.REAL, Types.DOUBLE).contains(type); }
    private static boolean character(int type) { return List.of(Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR).contains(type); }
    private static boolean temporal(int type) { return List.of(Types.DATE, Types.TIME, Types.TIMESTAMP, Types.TIME_WITH_TIMEZONE, Types.TIMESTAMP_WITH_TIMEZONE).contains(type); }
    private static boolean flag(int type) { return type == Types.BIT || type == Types.BOOLEAN; }
    private static boolean contains(String text, String part) { return text.toLowerCase(Locale.ROOT).contains(part.toLowerCase(Locale.ROOT)); }
    private String quoted(String name) { return quote + name.replace(quote, quote + quote) + quote; }
    private String quoted(TableId id) { return id.schema() == null || id.schema().isEmpty() ? quoted(id.name()) : quoted(id.schema()) + "." + quoted(id.name()); }
}
