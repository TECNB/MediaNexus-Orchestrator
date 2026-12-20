package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Durable rule-local changes survive response loss; payloads stay server-side. */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class AnimeFollowRssChanges implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AnimeFollowSubmissionStore submissions;
    public AnimeFollowRssChanges(JdbcTemplate jdbc,ObjectMapper json,AnimeFollowSubmissionStore submissions) {
        this.jdbc=jdbc;this.json=json;this.submissions=submissions;
    }

    @org.springframework.transaction.annotation.Transactional
    public void beginState(Change change, String seasonKey) {
        if (change.payload().path("enabled").asBoolean()) submissions.claim(seasonKey, change.ownerId());
        reserve(change);
        sending(change.operationId());
    }

    @org.springframework.transaction.annotation.Transactional
    public void finishState(Change change, String seasonKey, String outcome) {
        int updated = jdbc.update("UPDATE anime_follow_rss_changes SET status=? WHERE operation_id=? AND status='SENDING'",
                outcome, change.operationId());
        if (updated == 1 && change.payload().path("enabled").asBoolean()) submissions.accepted(seasonKey,change.ruleId());
    }
    @Override public void run(ApplicationArguments args) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS anime_follow_rss_changes (
                  operation_id CHAR(36) PRIMARY KEY, rule_id INT NOT NULL, owner_id BIGINT NOT NULL,
                  payload LONGTEXT NOT NULL, old_intent LONGTEXT NOT NULL, new_intent LONGTEXT NOT NULL,
                  status VARCHAR(24) NOT NULL, created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  pending_rule INT GENERATED ALWAYS AS (IF(status='SENDING',rule_id,NULL)) STORED,
                  UNIQUE KEY uk_follow_change_pending(pending_rule),
                  INDEX idx_follow_change_rule(rule_id,status)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }
    public record Change(String operationId,int ruleId,long ownerId,JsonNode payload,
                         AutoBangumiBindingRegistry.Intent oldIntent,AutoBangumiBindingRegistry.Intent newIntent,String status) {}
    java.util.Set<Integer> automaticPauses() {
        return java.util.Set.copyOf(jdbc.queryForList("""
            SELECT c.rule_id FROM anime_follow_rss_changes c
            WHERE c.status='CONFIRMED' AND JSON_EXTRACT(c.payload,'$.automatic')=true
            AND NOT EXISTS (SELECT 1 FROM anime_follow_rss_changes later
              WHERE later.rule_id=c.rule_id AND later.status='CONFIRMED' AND later.operation_id<>c.operation_id
                AND later.created_at>=c.created_at)
            """,Integer.class));
    }

    public Change pending(int ruleId) {
        return rows("SELECT * FROM anime_follow_rss_changes WHERE rule_id=? AND status='SENDING' ORDER BY created_at",ruleId)
                .stream().findFirst().orElse(null);
    }
    public Change get(String id) { return rows("SELECT * FROM anime_follow_rss_changes WHERE operation_id=?",id).stream().findFirst().orElse(null); }
    public void discardPreview(String id) {
        jdbc.update("UPDATE anime_follow_rss_changes SET status='CANCELLED' WHERE operation_id=? AND status='PREVIEW'",id);
    }
    public void cancelled(String id) { jdbc.update("UPDATE anime_follow_rss_changes SET status='CANCELLED' WHERE operation_id=? AND status='SENDING'",id); }
    public void reserve(Change c) {
        jdbc.update("INSERT INTO anime_follow_rss_changes(operation_id,rule_id,owner_id,payload,old_intent,new_intent,status) VALUES (?,?,?,?,?,?,'PREVIEW')",
                c.operationId(),c.ruleId(),c.ownerId(),encode(c.payload()),encode(c.oldIntent()),encode(c.newIntent()));
    }
    public void confirmed(String id) { jdbc.update("UPDATE anime_follow_rss_changes SET status='CONFIRMED' WHERE operation_id=?",id); }
    public void sending(String id) {
        if (jdbc.update("UPDATE anime_follow_rss_changes SET status='SENDING' WHERE operation_id=? AND status='PREVIEW'",id)!=1)
            throw new org.springframework.dao.DuplicateKeyException("原操作已被认领，禁止重复发送");
    }
    private List<Change> rows(String sql,Object value) {
        return jdbc.query(sql,(rs,n)-> {
            try { return new Change(rs.getString("operation_id"),rs.getInt("rule_id"),rs.getLong("owner_id"),
                    json.readTree(rs.getString("payload")),json.readValue(rs.getString("old_intent"),AutoBangumiBindingRegistry.Intent.class),
                    json.readValue(rs.getString("new_intent"),AutoBangumiBindingRegistry.Intent.class),rs.getString("status")); }
            catch(Exception invalid) { throw new IllegalStateException("换源操作记录不可读"); }
        },value);
    }
    String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch(Exception invalid) { throw new IllegalStateException("换源操作记录不可保存"); }
    }
}
