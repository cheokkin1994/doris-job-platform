package com.dorisjobs;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.*;
import java.util.regex.*;
import org.junit.jupiter.api.Test;

class ReadIndexSchemaTest {
    @Test void freshDatabaseIncludesAllStartupReadIndexesAndTheirColumns() throws Exception {
        String sql=Files.readString(Path.of("src/main/resources/db/migration/V1__platform_schema.sql"));
        String source=Files.readString(Path.of("src/main/java/com/dorisjobs/ReadIndexes.java"));
        Matcher entry=Pattern.compile("\"(ix_\\w+)\",new String\\[\\]\\{\"(\\w+)\",\"([^\"]+)\"\\}").matcher(source);
        int count=0;
        while(entry.find()) {
            count++;
            Matcher table=Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS "+entry.group(2)+" \\((.*?)\\) ENGINE=InnoDB;").matcher(sql);
            assertThat(table.find()).as(entry.group(2)).isTrue();
            Matcher index=Pattern.compile("KEY "+entry.group(1)+" \\(([^)]+)\\)").matcher(table.group(1));
            assertThat(index.find()).as(entry.group(1)).isTrue();
            assertThat(index.group(1).replaceAll("\\s+", "")).isEqualTo(entry.group(3));
        }
        assertThat(count).isEqualTo(10);
        assertThat(sql).contains("platform_job_id VARCHAR(64) GENERATED ALWAYS AS", "CREATE TABLE IF NOT EXISTS job_runtime_state", "CREATE TABLE IF NOT EXISTS overview_job_detail");
    }
}
