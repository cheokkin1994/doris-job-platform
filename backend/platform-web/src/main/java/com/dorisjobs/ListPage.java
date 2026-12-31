package com.dorisjobs;

import com.dorisjobs.sql.SqlPolicy;

import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;

public record ListPage<T>(List<T> items, long total) {
    public static final int SIZE = 20;

    public static long offset(int page) {
        SqlPolicy.require(page > 0, "页码无效");
        return (page - 1L) * SIZE;
    }

    public static String limit(int page) {
        return " LIMIT " + SIZE + " OFFSET " + offset(page);
    }

    public static long count(JdbcTemplate db, String from, List<?> args) {
        return db.queryForObject("SELECT COUNT(*) " + from, Long.class, args.toArray());
    }

    public static String term(String search) {
        return search.strip().toLowerCase(Locale.ROOT);
    }
}
