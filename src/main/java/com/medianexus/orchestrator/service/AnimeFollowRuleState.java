package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.service.AnimeFollowRssChanges.Change;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/** Serializes native subscribe and rule changes. A durable season claim also covers lost responses. */
@Service
public class AnimeFollowRuleState {
    private final AuthService auth;
    private final AutoBangumiClient ab;
    private final AutoBangumiBindingRegistry bindings;
    private final AnimeFollowRssChanges changes;
    private final AnimeFollowService follow;
    private final AutoBangumiProperties config;
    private final ObjectMapper json;

    public AnimeFollowRuleState(AuthService auth, AutoBangumiClient ab, AutoBangumiBindingRegistry bindings,
                                AnimeFollowRssChanges changes, AnimeFollowService follow, AutoBangumiProperties config,
                                ObjectMapper json) {
        this.auth = auth;
        this.ab = ab;
        this.bindings = bindings;
        this.changes = changes;
        this.follow = follow;
        this.config = config;
        this.json = json;
    }

    public State change(int ruleId, UUID operation, boolean enabled) {
        long owner = auth.requireAdminUser().getId();
        synchronized (follow) {
            try {
                Change existing = changes.get(operation.toString());
                if (existing != null) {
                    if (existing.ruleId() != ruleId || existing.payload().path("enabled").asBoolean() != enabled)
                        throw bad("操作编号与请求不匹配");
                    return reconcile(existing,owner);
                }
                var pending = changes.pending(ruleId);
                if (pending != null) {
                    State result = reconcile(pending,owner);
                    if ("UNKNOWN".equals(result.status())) throw bad("上次操作尚未核实，请稍后刷新并检查原操作");
                    return result;
                }
                JsonNode rule = bindings.inspectRule(ruleId);
                var intent = bindings.intentForRule(rule,owner);
                JsonNode rss = feed(rule);
                if (enabled) {
                    if (rule.path("needs_review").asBoolean() || intent.downloaderId().isBlank()
                            || "migration-disabled".equals(intent.downloaderId())
                            || !intent.downloaderId().equals(config.getDownloaderId()))
                        throw bad("规则或下载器绑定待核实，未恢复订阅");
                    Integer conflict = follow.enabledConflict(ab.rules(), intent, ruleId);
                    if (conflict != null) return new State("CONFLICT",conflict,"本季已有启用的订阅，可查看原订阅或替换 RSS");
                    bindings.recordRuleIntent(ruleId,intent);
                }
                var payload = json.createObjectNode().put("operation_id",operation.toString()).put("enabled",enabled);
                var expected = payload.putObject("expected");
                expected.set("rule",rule);
                expected.set("rss",rss);
                Change change = new Change(operation.toString(),ruleId,owner,payload,intent,intent,"SENDING");
                try {
                    changes.beginState(change,follow.seasonKey(intent));
                    return verify(change,ab.applyRuleState(ruleId,payload));
                } catch (DuplicateKeyException occupied) {
                    throw bad("本季已有操作待核实，请刷新后检查原操作");
                } catch (AutoBangumiClient.ApiFailure failure) {
                    if ("AutoBangumi HTTP_409".equals(failure.getMessage())) {
                        changes.finishState(change,follow.seasonKey(intent),"CANCELLED");
                        return cancelled(ruleId);
                    }
                    return unknown(ruleId);
                }
            } catch (org.springframework.web.server.ResponseStatusException rejected) {
                throw bindingFailure(rejected);
            }
        }
    }

    State automaticPause(int id, AutoBangumiBindingRegistry.Intent intent, JsonNode snapshot) {
        synchronized (follow) {
            if (changes.pending(id)!=null) return unknown(id);
            var rule=bindings.inspectRule(id);
            if (!snapshot.equals(rule) || !bindings.matches(intent,rule) || rule.path("deleted").asBoolean(true)
                    || rule.path("archived").asBoolean(true) || rule.path("needs_review").asBoolean(true))
                return cancelled(id);
            var rss=feed(rule);
            if (!rss.path("enabled").asBoolean()) return cancelled(id);
            String operation=UUID.randomUUID().toString();
            var payload=json.createObjectNode().put("operation_id",operation).put("enabled",false);
            var expected=payload.putObject("expected");
            expected.set("rule",rule);
            expected.set("rss",rss);
            var change=new Change(operation,id,intent.owner(),payload.deepCopy().put("automatic",true),intent,intent,"SENDING");
            changes.beginState(change,follow.seasonKey(intent));
            try { return verify(change,ab.applyRuleState(id,payload)); }
            catch (AutoBangumiClient.ApiFailure failure) {
                if ("AutoBangumi HTTP_409".equals(failure.getMessage())) {
                    changes.cancelled(operation);
                    return cancelled(id);
                }
                return unknown(id);
            }
        }
    }

    void recoverPause(Change pending) {
        synchronized (follow) { reconcile(pending,pending.ownerId()); }
    }

    public State inspect(UUID operation) {
        long owner = auth.requireAdminUser().getId();
        synchronized (follow) {
            try {
                Change change = changes.get(operation.toString());
                if (change == null) return new State("NOT_FOUND",null,"未找到操作记录，请刷新核对当前订阅");
                return reconcile(change,owner);
            } catch (org.springframework.web.server.ResponseStatusException rejected) {
                throw bindingFailure(rejected);
            }
        }
    }

    static BusinessException bindingFailure(org.springframework.web.server.ResponseStatusException failure) {
        if (failure.getStatusCode().is5xxServerError()) return new BusinessException(ErrorCode.SERVICE_UNAVAILABLE,
                "订阅绑定暂不可用，请稍后核实", org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        return new BusinessException(ErrorCode.BAD_REQUEST, failure.getReason());
    }

    private State reconcile(Change change, long owner) {
        if (change.ownerId() != owner || !change.payload().has("enabled")) throw bad("请先核实原订阅或换源操作");
        if ("CANCELLED".equals(change.status())) return cancelled(change.ruleId());
        if ("CONFIRMED".equals(change.status())) return confirmed(change);
        try {
            return verify(change,ab.rssOperation(change.operationId()));
        } catch (AutoBangumiClient.ApiFailure unavailable) {
            return unknown(change.ruleId());
        }
    }

    private State verify(Change change, JsonNode applied) {
        int id = change.ruleId();
        boolean enabled = change.payload().path("enabled").asBoolean();
        if (applied == null || !change.operationId().equals(applied.path("operation_id").asText())
                || !"APPLIED".equals(applied.path("status").asText()) || id != applied.path("rule_id").asInt()
                || !change.payload().path("enabled").equals(applied.path("enabled"))) return unknown(id);
        JsonNode rule = bindings.inspectRule(id);
        JsonNode rss = feed(rule);
        if (!bindings.matches(change.oldIntent(),rule) || rss.path("id").asInt() != applied.path("rss_id").asInt()
                || !rule.path("archived").isBoolean() || rule.path("archived").asBoolean() == enabled
                || !rule.path("deleted").isBoolean() || rule.path("deleted").asBoolean() == enabled
                || enabled && !rss.path("enabled").asBoolean()) return unknown(id);
        changes.finishState(change,follow.seasonKey(change.oldIntent()),"CONFIRMED");
        return confirmed(change);
    }

    private JsonNode feed(JsonNode rule) {
        JsonNode match = null;
        for (JsonNode rss : ab.read("rss")) {
            if (!rule.path("rss_link").asText().equals(rss.path("url").asText())) continue;
            if (match != null) throw bad("RSS 来源重复，请核实原订阅");
            match = rss;
        }
        if (match == null) throw bad("RSS 来源待核实，请刷新订阅");
        return match;
    }

    private State confirmed(Change change) {
        return new State("CONFIRMED",change.ruleId(),change.payload().path("enabled").asBoolean() ? "订阅已恢复" : "订阅已暂停");
    }
    private State unknown(int id) { return new State("UNKNOWN",id,"操作结果待核实，请查询原操作"); }
    private State cancelled(int id) { return new State("CANCELLED",id,"规则、共享源或迁移策略冲突，未修改，请刷新后核实"); }
    private BusinessException bad(String message) { return new BusinessException(ErrorCode.BAD_REQUEST,message); }

    @Schema(description="启停结果，冲突时规则编号指向已启用订阅")
    public record State(@Schema(description="CONFIRMED、CONFLICT、CANCELLED、NOT_FOUND 或 UNKNOWN") String status,
                        @Schema(description="未找到操作记录时为空", nullable=true)
                        @JsonProperty("rule_id") Integer ruleId, String message) {}
}
