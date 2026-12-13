package com.medianexus.orchestrator.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Durable pre-send reservation: unknown upstream writes must survive app restarts. */
@Component
@Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE)
public class AnimeFollowSubmissionStore implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private volatile boolean ready;
    private final UserActionQuotaService quota;
    public AnimeFollowSubmissionStore(JdbcTemplate jdbc, UserActionQuotaService quota) { this.jdbc = jdbc; this.quota = quota; }
    @Override public void run(ApplicationArguments args) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS anime_follow_submissions (
                  submission_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
                  owner_user_id BIGINT NOT NULL,
                  rule_id INT NULL,
                  status VARCHAR(24) NOT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        ready = true;
    }
    @org.springframework.transaction.annotation.Transactional
    public void reserve(String key, com.medianexus.orchestrator.model.User user) {
        claim(key, user.getId());
        quota.consumeDailyContentCreate(user, com.medianexus.orchestrator.model.UserActionType.ANIME_SUBSCRIBE_CREATE);
    }
    void claim(String key, long ownerId) {
        if (!ready) throw new IllegalStateException("AutoBangumi submission store starting");
        // Called only after a fresh upstream read found no matching rule. Never clear SENDING.
        jdbc.update("DELETE FROM anime_follow_submissions WHERE submission_key=? AND status='ACCEPTED'", key);
        jdbc.update("INSERT INTO anime_follow_submissions(submission_key,owner_user_id,status) VALUES (?,?,'SENDING')", key, ownerId);
    }
    public void accepted(String key, Integer ruleId) {
        jdbc.update("UPDATE anime_follow_submissions SET status='ACCEPTED',rule_id=? WHERE submission_key=?", ruleId, key);
    }
    public String key(String upstream, String title, int season) {
        try {
            String work = upstream + "\n" + title.strip().toLowerCase(java.util.Locale.ROOT) + "\n" + season;
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(work.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
