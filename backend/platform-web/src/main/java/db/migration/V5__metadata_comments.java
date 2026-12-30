package db.migration;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Keep the actual column definitions of pre-Flyway installations, including generated columns. */
public final class V5__metadata_comments extends BaseJavaMigration {
    private static final Pattern COLUMN = Pattern.compile("^  `([a-z_]+)` (.*)$");
    private final Properties labels = new Properties();
    private final int checksum;

    public V5__metadata_comments() {
        try (var input = getClass().getResourceAsStream("/db/v5-comments.properties")) {
            String text = new String(Objects.requireNonNull(input).readAllBytes(), StandardCharsets.UTF_8)
                    .replace("\r\n","\n");
            labels.load(new StringReader(text));
            var crc = new CRC32();
            crc.update(text.getBytes(StandardCharsets.UTF_8));
            checksum = (int) crc.getValue();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override public Integer getChecksum() { return checksum; }

    private String comment(String key) {
        return "'" + labels.getProperty(key).replace("'", "''") + "'";
    }

    @Override public void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        var tables = labels.stringPropertyNames().stream().filter(k -> !k.contains(".")).sorted().toList();
        var statements = new ArrayList<String>();
        try (var stmt = connection.createStatement()) {
            if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
                for (String key : new TreeSet<>(labels.stringPropertyNames()))
                    stmt.execute("COMMENT ON " + (key.contains(".") ? "COLUMN " : "TABLE ") + key + " IS " + comment(key));
                return;
            }
            // Prepare every statement before the first implicit DDL commit.
            for (String table : tables) {
                String ddl;
                try (var rs = stmt.executeQuery("SHOW CREATE TABLE `"+table+"`")) {
                    rs.next();
                    ddl = rs.getString(2);
                }
                statements.add(alter(table, ddl));
            }
            for (String sql : statements) stmt.execute(sql);
        }
    }

    private String alter(String table, String ddl) throws SQLException {
        var parts = new ArrayList<String>();
        parts.add("COMMENT = " + comment(table));
        var expected = new TreeSet<String>();
        for (String key : labels.stringPropertyNames())
            if (key.startsWith(table+".")) expected.add(key);
        for (String line : ddl.split("\n")) {
            var column = COLUMN.matcher(line);
            if (!column.matches()) continue;
            String key = table+"."+column.group(1);
            if (!expected.remove(key)) continue;
            String definition = column.group(2).replaceFirst(",$", "");
            // MySQL emits existing column comments at the end of these definitions.
            definition = definition.replaceFirst(" COMMENT '(?:[^']|'')*'$", "");
            if (definition.contains(" COMMENT '")) throw new SQLException("無法保留欄位定義 " + key);
            parts.add("MODIFY COLUMN `"+column.group(1)+"` "+definition+" COMMENT "+comment(key));
        }
        if (!expected.isEmpty()) throw new SQLException("無法核對欄位 " + expected);
        return "ALTER TABLE `"+table+"` "+String.join(",\n",parts);
    }
}
