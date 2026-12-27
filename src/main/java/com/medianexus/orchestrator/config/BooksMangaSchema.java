package com.medianexus.orchestrator.config;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class BooksMangaSchema implements ApplicationRunner {
    private final JdbcTemplate jdbc;

    public BooksMangaSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS books_manga_subscription (
                    admin_id BIGINT NOT NULL,
                    book_id VARCHAR(12) NOT NULL,
                    follow_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                    auto_download BOOLEAN NOT NULL DEFAULT FALSE,
                    baseline TEXT NOT NULL,
                    last_message VARCHAR(180) NOT NULL DEFAULT '',
                    PRIMARY KEY (admin_id, book_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }
}
