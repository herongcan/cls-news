package com.herc.clsnews.support;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.file.Path;
import java.sql.Connection;

public final class TestDb {

    private TestDb() {
    }

    public static JdbcTemplate create(Path dir) throws Exception {
        return create(dir, "news.db");
    }

    public static JdbcTemplate create(Path dir, String name) throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve(name));
        try (Connection c = ds.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("schema.sql"));
        }
        return new JdbcTemplate(ds);
    }

    public static long insert(JdbcTemplate jdbc, String itemId, long publishTime) {
        return insert(jdbc, itemId, "标题 " + itemId, "正文 " + itemId, publishTime);
    }

    public static long insert(JdbcTemplate jdbc, String itemId, String title, String content, long publishTime) {
        jdbc.update("""
                INSERT INTO news (item_id, title, content, url, publish_time, level, created_at)
                VALUES (?,?,?,?,?,?,?)
                """, itemId, title, content, "https://www.cls.cn/detail/" + itemId, publishTime, "B",
                publishTime);
        Long id = jdbc.queryForObject("SELECT id FROM news WHERE item_id = ?", Long.class, itemId);
        return id == null ? 0 : id;
    }

    public static void setStatus(JdbcTemplate jdbc, long id, String status) {
        jdbc.update("UPDATE news SET analysis_status = ? WHERE id = ?", status, id);
    }

    public static String status(JdbcTemplate jdbc, long id) {
        return jdbc.queryForObject("SELECT analysis_status FROM news WHERE id = ?", String.class, id);
    }
}
