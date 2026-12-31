package com.dorisjobs;

import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;

record ListPage<T>(List<T> items, long total) {
    static final int SIZE = 20;

    static long offset(int page) {
        SqlPolicy.require(page > 0, "页码无效");
        return (page - 1L) * SIZE;
    }

    static String limit(int page) {
        return " LIMIT " + SIZE + " OFFSET " + offset(page);
    }

    static long count(JdbcTemplate db, String from, List<?> args) {
        return db.queryForObject("SELECT COUNT(*) " + from, Long.class, args.toArray());
    }

    static String term(String search) {
        return search.strip().toLowerCase(Locale.ROOT);
    }
}
