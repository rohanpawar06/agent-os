package com.agentos.service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.zaxxer.hikari.HikariDataSource;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import com.agentos.security.AgentOsAccessPolicy;
import com.agentos.security.TenantContext;

/** Tenant-scoped, read-only database operations with administrator-defined table allowlists. */
@Service
public class DatabaseService {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]{0,62}");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]{1,253}|[0-9A-Fa-f:]{2,45}");
    private static final Set<String> FILTER_OPERATORS = Set.of("eq", "ne", "gt", "gte", "lt", "lte", "contains", "is_null", "is_not_null");
    private static final int MAX_TABLES_PER_TENANT = 100;
    private static final int MAX_ROWS = 100;
    private static final int MAX_COLUMNS = 25;
    private static final int MAX_RESULT_CHARS = 32_000;
    private static final int MAX_CELL_CHARS = 256;

    private final Map<String, Map<String, DatabaseConnector>> connectorsByTenant;
    private final AgentOsAccessPolicy accessPolicy;

    public DatabaseService(@Value("${agentos.database-connectors:}") String connectorJson,
                           AgentOsAccessPolicy accessPolicy,
                           ObjectMapper objectMapper) {
        this.accessPolicy = accessPolicy;
        this.connectorsByTenant = parseConnectors(connectorJson, accessPolicy, objectMapper);
    }

    public boolean configuredForCurrentTenant() {
        return !connectorsForCurrentTenant().isEmpty();
    }

    public List<Map<String, Object>> allTools() {
        Map<String, DatabaseConnector> connectors = connectorsForCurrentTenant();
        if (connectors.isEmpty()) return List.of();
        List<String> serviceNames = connectors.keySet().stream().sorted().toList();
        List<String> tableNames = connectors.values().stream().flatMap(connector -> connector.tables().stream())
                .map(TableRef::qualifiedName).distinct().sorted().toList();
        List<String> schemaNames = connectors.values().stream().flatMap(connector -> connector.tables().stream())
                .map(TableRef::schema).distinct().sorted().toList();

        Map<String, Object> serviceProperty = Map.of("type", "string", "enum", serviceNames,
                "description", "Choose a database configured for the authenticated account.");
        Map<String, Object> tableProperty = Map.of("type", "string", "enum", tableNames,
                "description", "Choose an allowlisted schema.table name.");

        List<Map<String, Object>> filters = List.of(Map.of(
                "type", "object",
                "properties", Map.of(
                        "column", Map.of("type", "string", "description", "Allowlisted column name."),
                        "operator", Map.of("type", "string", "enum", List.of("eq", "ne", "gt", "gte", "lt", "lte", "contains", "is_null", "is_not_null")),
                        "value", Map.of("anyOf", List.of(Map.of("type", "string"), Map.of("type", "number"), Map.of("type", "boolean")),
                                "description", "A text, number, or boolean filter value.")),
                "required", List.of("column", "operator")));

        Map<String, Object> listProperties = new LinkedHashMap<>();
        listProperties.put("service", serviceProperty);
        listProperties.put("schema", Map.of("type", "string", "enum", schemaNames, "description", "Optional allowlisted schema filter."));
        Map<String, Object> tableProperties = new LinkedHashMap<>();
        tableProperties.put("service", serviceProperty);
        tableProperties.put("table", tableProperty);
        Map<String, Object> readProperties = new LinkedHashMap<>(tableProperties);
        readProperties.put("columns", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Optional allowlisted columns."));
        readProperties.put("filters", Map.of("type", "array", "items", filters.getFirst(), "description", "Optional AND-combined filters; values are bound parameters."));
        readProperties.put("order_by", Map.of("type", "string", "description", "Optional allowlisted column to sort by."));
        readProperties.put("direction", Map.of("type", "string", "enum", List.of("asc", "desc")));
        readProperties.put("limit", Map.of("type", "integer", "description", "Maximum rows to return (1-100, default 25)."));
        readProperties.put("offset", Map.of("type", "integer", "description", "Rows to skip (0-10000, default 0)."));

        return List.of(
                tool("list_database_tables", "List tables in a configured database. Only administrator-allowlisted tables are shown.",
                        listProperties, List.of("service")),
                tool("describe_database_table", "Describe columns and data types for an allowlisted database table.",
                        tableProperties, List.of("service", "table")),
                tool("read_database_table", "Read rows from an allowlisted table using bound filters. Writes and free-form SQL are not supported.",
                        readProperties, List.of("service", "table")));
    }

    public FileSystemService.ToolOutput execute(String name, Map<String, Object> input) {
        String serviceName = requiredText(input.get("service"), "Choose a configured database service.");
        DatabaseConnector connector = connectorsForCurrentTenant().get(serviceName);
        if (connector == null) throw new IllegalArgumentException("That database service is not configured for this account.");
        if (accessPolicy != null) accessPolicy.require("databases." + name);
        try (Connection connection = readOnlyConnection(connector)) {
            return switch (name) {
                case "list_database_tables" -> listTables(connection, connector, input);
                case "describe_database_table" -> describeTable(connection, connector, input);
                case "read_database_table" -> readTable(connection, connector, input);
                default -> throw new IllegalArgumentException("Unsupported database operation: " + name);
            };
        } catch (SQLException exception) {
            throw new IllegalStateException("The database operation failed. Check connector availability and read-only account permissions.", exception);
        }
    }

    @PreDestroy
    public void closePools() {
        connectorsByTenant.values().forEach(tenant -> tenant.values().forEach(connector -> connector.dataSource().close()));
    }

    private FileSystemService.ToolOutput listTables(Connection connection, DatabaseConnector connector, Map<String, Object> input) throws SQLException {
        String requestedSchema = optionalText(input.get("schema"), "Schema must be text.");
        List<Map<String, Object>> entries = new ArrayList<>();
        DatabaseMetaData metadata = connection.getMetaData();
        for (TableRef table : connector.tables()) {
            if (requestedSchema != null && !requestedSchema.equals(table.schema())) continue;
            if (!exists(metadata, connector, table)) continue;
            entries.add(Map.of("schema", table.schema(), "table", table.name(), "qualifiedName", table.qualifiedName()));
        }
        return new FileSystemService.ToolOutput(Map.of("service", connector.name(), "tables", entries), null);
    }

    private FileSystemService.ToolOutput describeTable(Connection connection, DatabaseConnector connector, Map<String, Object> input) throws SQLException {
        TableRef table = allowlistedTable(connector, requiredText(input.get("table"), "Choose an allowlisted table."));
        List<ColumnInfo> columns = columns(connection.getMetaData(), connector, table);
        return new FileSystemService.ToolOutput(Map.of("service", connector.name(), "table", table.qualifiedName(),
                "columns", columns.stream().map(column -> Map.of("name", column.name(), "type", column.type(),
                        "nullable", column.nullable(), "size", column.size())).toList()), null);
    }

    private FileSystemService.ToolOutput readTable(Connection connection, DatabaseConnector connector, Map<String, Object> input) throws SQLException {
        TableRef table = allowlistedTable(connector, requiredText(input.get("table"), "Choose an allowlisted table."));
        List<ColumnInfo> available = columns(connection.getMetaData(), connector, table);
        Map<String, ColumnInfo> columnsByName = new LinkedHashMap<>();
        available.forEach(column -> columnsByName.put(column.name(), column));
        List<String> selectedColumns = selectedColumns(input.get("columns"), columnsByName);
        List<Filter> filters = parseFilters(input.get("filters"), columnsByName);
        String orderBy = optionalText(input.get("order_by"), "order_by must be text.");
        if (orderBy != null && !columnsByName.containsKey(orderBy)) throw new IllegalArgumentException("order_by must be an allowlisted column.");
        String direction = optionalText(input.get("direction"), "direction must be text.");
        direction = direction == null ? "ASC" : direction.toUpperCase(Locale.ROOT);
        if (!direction.equals("ASC") && !direction.equals("DESC")) throw new IllegalArgumentException("direction must be asc or desc.");
        int limit = integerInput(input.get("limit"), 25, 1, MAX_ROWS, "limit must be between 1 and 100.");
        int offset = integerInput(input.get("offset"), 0, 0, 10_000, "offset must be between 0 and 10000.");

        String quote = connector.provider().equals("postgresql") ? "\"" : "`";
        String projection = String.join(", ", selectedColumns.stream().map(column -> quote + column + quote).toList());
        StringBuilder sql = new StringBuilder("SELECT ").append(projection).append(" FROM ")
                .append(quote).append(table.schema()).append(quote).append(".")
                .append(quote).append(table.name()).append(quote);
        List<Object> parameters = new ArrayList<>();
        appendFilters(sql, parameters, filters, connector.provider(), quote);
        if (orderBy != null) sql.append(" ORDER BY ").append(quote).append(orderBy).append(quote).append(" ").append(direction);
        sql.append(" LIMIT ? OFFSET ?");
        parameters.add(limit + 1);
        parameters.add(offset);

        List<Map<String, Object>> rows = new ArrayList<>();
        boolean truncated = false;
        int resultChars = 0;
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            statement.setQueryTimeout(20);
            bind(statement, parameters);
            try (ResultSet resultSet = statement.executeQuery()) {
                ResultSetMetaData resultMetadata = resultSet.getMetaData();
                while (resultSet.next()) {
                    if (rows.size() >= limit) {
                        truncated = true;
                        break;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    int rowChars = 2;
                    for (int index = 1; index <= resultMetadata.getColumnCount(); index++) {
                        String columnName = resultMetadata.getColumnLabel(index);
                        Object value = cellValue(resultSet.getObject(index));
                        row.put(columnName, value);
                        rowChars += columnName.length() + String.valueOf(value).length() + 6;
                    }
                    if (resultChars + rowChars > MAX_RESULT_CHARS) {
                        truncated = true;
                        break;
                    }
                    resultChars += rowChars;
                    rows.add(row);
                }
            }
        }
        return new FileSystemService.ToolOutput(Map.of("service", connector.name(), "table", table.qualifiedName(),
                "columns", selectedColumns, "rows", rows, "limit", limit, "offset", offset, "truncated", truncated), null);
    }

    private static Connection readOnlyConnection(DatabaseConnector connector) throws SQLException {
        Connection connection = connector.dataSource().getConnection();
        try {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            return connection;
        } catch (SQLException exception) {
            try { connection.close(); } catch (SQLException ignored) { }
            throw exception;
        }
    }

    private static boolean exists(DatabaseMetaData metadata, DatabaseConnector connector, TableRef table) throws SQLException {
        String catalog = connector.provider().equals("mysql") ? table.schema() : null;
        String schemaPattern = connector.provider().equals("mysql") ? null : table.schema();
        try (ResultSet result = metadata.getTables(catalog, schemaPattern, table.name(), new String[]{"TABLE", "VIEW"})) {
            return result.next();
        }
    }

    private static List<ColumnInfo> columns(DatabaseMetaData metadata, DatabaseConnector connector, TableRef table) throws SQLException {
        String catalog = connector.provider().equals("mysql") ? table.schema() : null;
        String schemaPattern = connector.provider().equals("mysql") ? null : table.schema();
        List<ColumnInfo> result = new ArrayList<>();
        try (ResultSet rows = metadata.getColumns(catalog, schemaPattern, table.name(), null)) {
            while (rows.next()) {
                result.add(new ColumnInfo(rows.getString("COLUMN_NAME"), rows.getString("TYPE_NAME"),
                        rows.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls, rows.getInt("COLUMN_SIZE")));
            }
        }
        if (result.isEmpty()) throw new IllegalArgumentException("The allowlisted database table does not exist or has no visible columns.");
        return List.copyOf(result);
    }

    private static List<String> selectedColumns(Object raw, Map<String, ColumnInfo> available) {
        if (raw == null) {
            if (available.size() > MAX_COLUMNS) throw new IllegalArgumentException("This table has more than 25 columns. Specify up to 25 columns to read.");
            return List.copyOf(available.keySet());
        }
        if (!(raw instanceof List<?> values) || values.isEmpty() || values.size() > MAX_COLUMNS) {
            throw new IllegalArgumentException("columns must list between 1 and 25 allowlisted column names.");
        }
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        for (Object value : values) {
            if (!(value instanceof String column) || !available.containsKey(column)) {
                throw new IllegalArgumentException("columns must contain only names returned by describe_database_table.");
            }
            selected.add(column);
        }
        return List.copyOf(selected);
    }

    private static List<Filter> parseFilters(Object raw, Map<String, ColumnInfo> columns) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> values) || values.size() > 10) throw new IllegalArgumentException("filters must contain at most 10 conditions.");
        List<Filter> filters = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> item) || !(item.get("column") instanceof String column)
                    || !(item.get("operator") instanceof String rawOperator)) {
                throw new IllegalArgumentException("Each filter requires a column and operator.");
            }
            if (!columns.containsKey(column)) throw new IllegalArgumentException("Filters may use only columns returned by describe_database_table.");
            String operator = rawOperator.toLowerCase(Locale.ROOT);
            if (!FILTER_OPERATORS.contains(operator)) throw new IllegalArgumentException("The filter operator is not supported.");
            Object filterValue = item.get("value");
            boolean nullOperator = operator.equals("is_null") || operator.equals("is_not_null");
            if (nullOperator && filterValue != null) throw new IllegalArgumentException("Null filters do not accept a value.");
            if (!nullOperator && !(filterValue instanceof String || filterValue instanceof Number || filterValue instanceof Boolean)) {
                throw new IllegalArgumentException("Filter values must be text, numbers, or booleans.");
            }
            if (filterValue instanceof String text && text.length() > 2_000) throw new IllegalArgumentException("Filter values must be shorter than 2,000 characters.");
            if (operator.equals("contains") && !(filterValue instanceof String)) throw new IllegalArgumentException("contains filters require text.");
            filters.add(new Filter(column, operator, filterValue));
        }
        return List.copyOf(filters);
    }

    private static void appendFilters(StringBuilder sql, List<Object> parameters, List<Filter> filters, String provider, String quote) {
        if (filters.isEmpty()) return;
        sql.append(" WHERE ");
        List<String> conditions = new ArrayList<>();
        for (Filter filter : filters) {
            String column = quote + filter.column() + quote;
            switch (filter.operator()) {
                case "eq" -> { conditions.add(column + " = ?"); parameters.add(filter.value()); }
                case "ne" -> { conditions.add(column + " <> ?"); parameters.add(filter.value()); }
                case "gt" -> { conditions.add(column + " > ?"); parameters.add(filter.value()); }
                case "gte" -> { conditions.add(column + " >= ?"); parameters.add(filter.value()); }
                case "lt" -> { conditions.add(column + " < ?"); parameters.add(filter.value()); }
                case "lte" -> { conditions.add(column + " <= ?"); parameters.add(filter.value()); }
                case "is_null" -> conditions.add(column + " IS NULL");
                case "is_not_null" -> conditions.add(column + " IS NOT NULL");
                case "contains" -> {
                    if (provider.equals("postgresql")) {
                        conditions.add("POSITION(? IN CAST(" + column + " AS TEXT)) > 0");
                    } else {
                        conditions.add("LOCATE(?, CAST(" + column + " AS CHAR)) > 0");
                    }
                    parameters.add(filter.value());
                }
                default -> throw new IllegalArgumentException("The filter operator is not supported.");
            }
        }
        sql.append(String.join(" AND ", conditions));
    }

    private static void bind(PreparedStatement statement, List<Object> parameters) throws SQLException {
        for (int index = 0; index < parameters.size(); index++) statement.setObject(index + 1, parameters.get(index));
    }

    private static Object cellValue(Object value) {
        if (value == null) return null;
        if (value instanceof byte[] bytes) return "[binary " + bytes.length + " bytes omitted]";
        if (value instanceof java.sql.Blob) return "[binary value omitted]";
        if (value instanceof java.sql.Clob) return "[large text value omitted]";
        if (value instanceof String text && text.length() > MAX_CELL_CHARS) return text.substring(0, MAX_CELL_CHARS) + "…";
        if (value instanceof Number || value instanceof Boolean || value instanceof String) return value;
        String text = value.toString();
        return text.length() > MAX_CELL_CHARS ? text.substring(0, MAX_CELL_CHARS) + "…" : text;
    }

    private static TableRef allowlistedTable(DatabaseConnector connector, String name) {
        return connector.tables().stream().filter(table -> table.qualifiedName().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("That table is not allowlisted for this account."));
    }

    private Map<String, DatabaseConnector> connectorsForCurrentTenant() {
        return connectorsByTenant.getOrDefault(TenantContext.tenantId(), Map.of());
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> properties, List<String> required) {
        return Map.of("name", name, "description", description,
                "inputSchema", Map.of("type", "object", "properties", properties, "required", required));
    }

    private static Map<String, Map<String, DatabaseConnector>> parseConnectors(String json, AgentOsAccessPolicy accessPolicy, ObjectMapper mapper) {
        if (json == null || json.isBlank()) return Map.of();
        Map<String, Map<String, DatabaseConnector>> result = new LinkedHashMap<>();
        try {
            Map<String, Object> tenants = mapper.readValue(json, new TypeReference<Map<String, Object>>() { });
            for (Map.Entry<String, Object> tenantEntry : tenants.entrySet()) {
                if (!tenantEntry.getKey().matches("[A-Za-z0-9_-]{1,64}") || !(tenantEntry.getValue() instanceof Map<?, ?> rawConnectors)) {
                    throw new IllegalStateException("AGENTOS_DATABASE_CONNECTORS must map tenant IDs to connector objects.");
                }
                Map<String, DatabaseConnector> tenantConnectors = new LinkedHashMap<>();
                for (Map.Entry<?, ?> connectorEntry : rawConnectors.entrySet()) {
                    if (!(connectorEntry.getKey() instanceof String name) || !name.matches("[A-Za-z0-9_-]{1,64}")
                            || !(connectorEntry.getValue() instanceof Map<?, ?> rawConfig)) {
                        throw new IllegalStateException("AGENTOS_DATABASE_CONNECTORS contains an invalid connector name or definition.");
                    }
                    tenantConnectors.put(name, parseConnector(tenantEntry.getKey(), name, stringMap(rawConfig), accessPolicy));
                }
                int tableCount = tenantConnectors.values().stream().mapToInt(connector -> connector.tables().size()).sum();
                if (tableCount > MAX_TABLES_PER_TENANT) throw new IllegalStateException("Each tenant may allow at most 100 database tables.");
                result.put(tenantEntry.getKey(), Map.copyOf(tenantConnectors));
            }
            return Map.copyOf(result);
        } catch (RuntimeException exception) {
            if (exception instanceof IllegalStateException stateException) throw stateException;
            throw new IllegalStateException("AGENTOS_DATABASE_CONNECTORS must be valid JSON with PostgreSQL/MySQL connector definitions.", exception);
        }
    }

    private static DatabaseConnector parseConnector(String tenantId, String name, Map<String, Object> config, AgentOsAccessPolicy accessPolicy) {
        String provider = requiredText(config.get("provider"), "Each database connector must define provider.").toLowerCase(Locale.ROOT);
        if (!provider.equals("postgresql") && !provider.equals("mysql")) throw new IllegalStateException("Database provider must be postgresql or mysql.");
        String host = requiredText(config.get("host"), "Each database connector must define host.");
        if (!HOST.matcher(host).matches() || host.contains("..") || host.startsWith(".") || host.endsWith(".")) {
            throw new IllegalStateException("Database host must be a hostname, IPv4 address, or IPv6 address.");
        }
        String database = requiredText(config.get("database"), "Each database connector must define database.");
        if (!IDENTIFIER.matcher(database).matches()) throw new IllegalStateException("Database name must contain only letters, numbers, underscores, and dollar signs.");
        String username = requiredText(config.get("username"), "Each database connector must define username.");
        String password = requiredText(config.get("password"), "Each database connector must define password.");
        if (username.length() > 256 || password.length() > 1024) throw new IllegalStateException("Database credentials exceed configured limits.");
        int defaultPort = provider.equals("postgresql") ? 5432 : 3306;
        int port = integerConfig(config.get("port"), defaultPort);
        if (port < 1 || port > 65535) throw new IllegalStateException("Database port must be between 1 and 65535.");
        String sslMode = config.get("sslMode") instanceof String value ? value.trim().toLowerCase(Locale.ROOT)
                : (provider.equals("postgresql") ? "verify-full" : "verify_identity");
        boolean localHost = host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("::1") || host.equals("[::1]");
        if (provider.equals("postgresql") && !Set.of("disable", "require", "verify-ca", "verify-full").contains(sslMode)) {
            throw new IllegalStateException("PostgreSQL sslMode must be disable, require, verify-ca, or verify-full.");
        }
        if (provider.equals("mysql") && !Set.of("disabled", "required", "verify_ca", "verify_identity").contains(sslMode)) {
            throw new IllegalStateException("MySQL sslMode must be disabled, required, verify_ca, or verify_identity.");
        }
        boolean disabled = sslMode.equals("disable") || sslMode.equals("disabled");
        if (disabled && ((accessPolicy != null && accessPolicy.tenantMode()) || !localHost)) {
            throw new IllegalStateException("Database TLS can be disabled only for loopback connectors in local mode.");
        }

        if (!(config.get("tables") instanceof List<?> rawTables) || rawTables.isEmpty()) {
            throw new IllegalStateException("Each database connector must define an explicit tables allowlist.");
        }
        if (rawTables.size() > MAX_TABLES_PER_TENANT) throw new IllegalStateException("A database connector may allow at most 100 tables.");
        Set<TableRef> tables = new LinkedHashSet<>();
        for (Object rawTable : rawTables) {
            if (!(rawTable instanceof String qualified) || qualified.length() > 127) throw new IllegalStateException("Database table allowlist entries must use schema.table names.");
            String[] parts = qualified.split("\\.", -1);
            if (parts.length != 2 || !IDENTIFIER.matcher(parts[0]).matches() || !IDENTIFIER.matcher(parts[1]).matches()) {
                throw new IllegalStateException("Database table allowlist entries must use safe schema.table identifiers.");
            }
            if (provider.equals("mysql") && !parts[0].equalsIgnoreCase(database)) {
                throw new IllegalStateException("MySQL table allowlists must use the configured database name as the schema.");
            }
            tables.add(new TableRef(parts[0], parts[1]));
        }

        String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        String jdbcUrl;
        if (provider.equals("postgresql")) {
            jdbcUrl = "jdbc:postgresql://" + formattedHost + ":" + port + "/" + database
                    + "?sslmode=" + sslMode + "&connectTimeout=8&socketTimeout=30&ApplicationName=AgentOS";
        } else {
            String mysqlSsl = switch (sslMode) {
                case "disabled" -> "DISABLED";
                case "required" -> "REQUIRED";
                case "verify_ca" -> "VERIFY_CA";
                default -> "VERIFY_IDENTITY";
            };
            jdbcUrl = "jdbc:mysql://" + formattedHost + ":" + port + "/" + database
                    + "?sslMode=" + mysqlSsl + "&connectTimeout=8000&socketTimeout=30000&serverTimezone=UTC";
        }
        HikariDataSource pool = new HikariDataSource();
        pool.setPoolName("AgentOS-" + tenantId + "-" + name);
        pool.setJdbcUrl(jdbcUrl);
        pool.setUsername(username);
        pool.setPassword(password);
        pool.setReadOnly(true);
        pool.setMaximumPoolSize(3);
        pool.setMinimumIdle(0);
        pool.setConnectionTimeout(8_000);
        pool.setValidationTimeout(5_000);
        return new DatabaseConnector(name, provider, Set.copyOf(tables), pool);
    }

    private static String requiredText(Object value, String message) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException(message);
        return text.trim();
    }

    private static String optionalText(Object value, String message) {
        if (value == null) return null;
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException(message);
        return text.trim();
    }

    private static int integerInput(Object value, int fallback, int min, int max, String message) {
        if (value == null) return fallback;
        if (!(value instanceof Number number)) throw new IllegalArgumentException(message);
        int parsed = number.intValue();
        if (number.doubleValue() != parsed || parsed < min || parsed > max) throw new IllegalArgumentException(message);
        return parsed;
    }

    private static int integerConfig(Object value, int fallback) {
        if (value == null) return fallback;
        if (!(value instanceof Number number) || number.doubleValue() != number.intValue()) throw new IllegalStateException("Database port must be an integer.");
        return number.intValue();
    }

    private static Map<String, Object> stringMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> {
            if (!(key instanceof String name)) throw new IllegalStateException("Database connector keys must be strings.");
            result.put(name, value);
        });
        return result;
    }

    private record DatabaseConnector(String name, String provider, Set<TableRef> tables, HikariDataSource dataSource) { }
    private record TableRef(String schema, String name) {
        String qualifiedName() { return schema + "." + name; }
    }
    private record ColumnInfo(String name, String type, boolean nullable, int size) { }
    private record Filter(String column, String operator, Object value) { }
}
