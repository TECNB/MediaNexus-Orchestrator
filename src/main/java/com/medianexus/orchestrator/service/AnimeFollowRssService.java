package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import io.swagger.v3.oas.annotations.media.Schema;
import java.net.URI;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class AnimeFollowRssService {
    private final AuthService auth;
    private final AutoBangumiClient ab;
    private final AnimeFollowService follow;
    private final AutoBangumiBindingRegistry bindings;
    private final AnimeFollowRssChanges changes;
    private final ObjectMapper json;
    private final AnimeBackfillPreview preview;
    private final AnimeFollowBackfill backfill;
    public AnimeFollowRssService(AuthService auth,AutoBangumiClient ab,AnimeFollowService follow,
                                 AutoBangumiBindingRegistry bindings,AnimeFollowRssChanges changes,ObjectMapper json,
                                 AnimeBackfillPreview preview, AnimeFollowBackfill backfill) {
        this.preview = preview;
        this.backfill = backfill;
        this.auth=auth;this.ab=ab;this.follow=follow;this.bindings=bindings;this.changes=changes;this.json=json;
    }

    public synchronized Preview preview(int ruleId,Selection request) {
        try {
            return previewReplacement(ruleId, request);
        } catch (org.springframework.web.server.ResponseStatusException rejected) {
            throw AnimeFollowRuleState.bindingFailure(rejected);
        }
    }

    private Preview previewReplacement(int ruleId, Selection request) {
        var owner=auth.requireAdminUser();
        if (changes.pending(ruleId)!=null) throw conflict("该规则上次换源结果待核实，请先续接原操作");
        JsonNode rule=bindings.inspectRule(ruleId);
        var previous=bindings.intentForRule(rule,owner.getId());
        ObjectNode replacement=json.createObjectNode();
        JsonNode candidate;
        String parser;
        if (request.candidateRef()!=null && !request.candidateRef().isBlank()) {
            if (request.rssUrl()!=null && !request.rssUrl().isBlank()) throw bad("搜索候选与手动链接只能选择一种");
            candidate=follow.replacementCandidate(request.candidateRef(),owner.getId());
            String host=URI.create(validateUrl(candidate.path("rss_link").asText())).getHost();
            parser=Set.of("mikanani.me","mikanime.tv").contains(host)?"mikan":"parser";
        } else {
            parser=request.parser();
            if (!Set.of("mikan","tmdb","parser").contains(parser==null?"":parser)) throw bad("请选择 RSS 解析方式");
            candidate=manualCandidate(previous.title(),validateUrl(request.rssUrl()),parser);
        }
        var identity=bindings.verify(candidate,owner.getId());
        if (identity.tmdbId()!=previous.tmdbId() || identity.season()!=previous.season()
                || identity.episodeOffset()!=previous.episodeOffset())
            throw bad("新源与当前作品、季度或集号偏移不符，未换源");
        String url=identity.rssUrl();
        for(String field:List.of("group_name","title_raw","dpi","subtitle","source"))
            replacement.set(field,candidate.has(field)?candidate.get(field):json.nullNode());
        String originalUrl=rule.path("rss_link").asText();
        if (originalUrl.contains(",")) throw bad("该规则包含多个 RSS，请先选择单一来源规则");
        JsonNode feeds=ab.read("rss");
        List<JsonNode> matched=new ArrayList<>();
        for(JsonNode feed:feeds) if(originalUrl.equals(feed.path("url").asText())) matched.add(feed);
        if(matched.size()!=1) throw bad("原 RSS 条目缺失或重复，未保存");
        replacement.put("rss_url",url);replacement.put("parser",parser);
        var next=new AutoBangumiBindingRegistry.Intent(previous.origin(),url,replacement.path("title_raw").asText(),
                replacement.path("group_name").asText(""),previous.season(),previous.sourceSeason(),previous.rawSeason(),
                previous.seasonOffset(),previous.episodeOffset(),previous.downloaderId(),previous.title(),previous.originalTitle(),previous.tmdbId(),previous.owner());
        bindings.requireRssAvailable(previous,next,ruleId);
        String operation=UUID.randomUUID().toString();
        ObjectNode payload=json.createObjectNode();payload.put("operation_id",operation);
        payload.set("expected",json.createObjectNode().set("rule",rule));
        ((ObjectNode)payload.get("expected")).set("rss",matched.get(0));payload.set("replacement",replacement);
        AnimeBackfillPreview.Plan plan;
        try {
            plan = preview.inspect(ruleId, next, payload);
        } catch (RuntimeException unavailable) {
            throw bad("未能读取完整的 RSS 资源或库存，请重试");
        }
        changes.reserve(new AnimeFollowRssChanges.Change(operation,ruleId,owner.getId(),payload,previous,next,"PREVIEW"));
        return new Preview(operation,ruleId,"PREVIEW",URI.create(url).getHost(),next.groupName(),"保留季度、集号偏移、启停状态和历史", plan, null);
    }

    private JsonNode manualCandidate(String title, String url, String parser) {
        for (String site:ab.providers()) {
            if ("mikan".equals(parser) && !"mikan".equals(site)) continue;
            for (JsonNode candidate:ab.search(title,site))
                if (url.equals(candidate.path("rss_link").asText())) return candidate;
        }
        throw bad("未能从站点候选核实手动 RSS 的作品与季度，请选择搜索候选");
    }

    public Preview saveAndFill(String operationId, boolean includeExceptions) {
        Preview saved = confirm(operationId);
        if (!"CONFIRMED".equals(saved.status())) return saved;
        var change = changes.get(operationId);
        var approved = change.payload().path("approved");
        if (approved.isEmpty() || !bindings.matches(change.newIntent(), bindings.inspectRule(change.ruleId())))
            return response(change, "CONFIRMED", "RSS 已保存，当前没有可确认的补集资源");
        var batch = backfill.submit(saved.ruleId(), UUID.fromString(operationId), includeExceptions, approved);
        long count = batch.results().stream().filter(item -> "SUBMITTED".equals(item.status())).count();
        return new Preview(operationId, saved.ruleId(), saved.status(), saved.rssUrl(), saved.group(),
                "RSS 已保存，已提交 " + count + " 集。" + batch.message(), null, batch);
    }

    public Preview confirm(String operationId) {
        synchronized (follow) {
            try {
                return confirmSelectedRule(operationId);
            } catch (org.springframework.web.server.ResponseStatusException rejected) {
                throw AnimeFollowRuleState.bindingFailure(rejected);
            }
        }
    }

    private Preview confirmSelectedRule(String operationId) {
        var user=auth.requireAdminUser();
        var change=changes.get(UUID.fromString(operationId).toString());
        if(change==null || change.ownerId()!=user.getId() || !change.payload().has("replacement")) throw bad("换源操作不存在");
        if("CONFIRMED".equals(change.status())) return response(change,"CONFIRMED","RSS 已保存，原规则与历史保留");
        if("CANCELLED".equals(change.status())) return response(change,"CANCELLED","原规则或 RSS 已变化，未覆盖；请刷新后重新预览");
        try {
            JsonNode expected=change.payload().path("expected");
            if ("PREVIEW".equals(change.status()) && !expected.path("rule").path("archived").asBoolean()
                    && !expected.path("rule").path("deleted").asBoolean() && expected.path("rss").path("enabled").asBoolean()) {
                Integer occupied=follow.enabledConflict(ab.rules(),change.oldIntent(),change.ruleId());
                if (occupied!=null) {
                    changes.discardPreview(operationId);
                    return response(change,"CANCELLED","本季存在其他启用源，请先核对订阅 #"+occupied);
                }
            }
            JsonNode applied=ab.rssOperation(operationId);
            if(applied==null) {
                if ("SENDING".equals(change.status())) throw conflict("原操作尚未查到结果，请稍后再核实，未重放换源");
                try { bindings.requireRssAvailable(change.oldIntent(),change.newIntent(),change.ruleId()); }
                catch(org.springframework.web.server.ResponseStatusException occupied) {
                    changes.discardPreview(operationId);
                    return response(change,"CANCELLED","新 RSS 已被其他规则绑定，请重新选择来源");
                }
                bindings.recordRuleIntent(change.ruleId(),change.oldIntent());
                changes.sending(operationId);
                try { applied=ab.applyRssChange(change.ruleId(),change.payload()); }
                catch(AutoBangumiClient.ApiFailure failure) {
                    if(!"AutoBangumi HTTP_409".equals(failure.getMessage())) throw failure;
                    applied=ab.rssOperation(operationId);
                    if(applied==null) {
                        changes.cancelled(operationId);
                        return response(change,"CANCELLED","原规则或 RSS 已变化，未覆盖；请刷新后重新预览");
                    }
                }
            }
            if (!"APPLIED".equals(applied.path("status").asText()) || !operationId.equals(applied.path("operation_id").asText())
                    || applied.path("rule_id").asInt()!=change.ruleId()) throw conflict("换源响应未核实，请查询原操作");
            JsonNode current=bindings.inspectRule(change.ruleId());
            if(!bindings.matches(change.newIntent(),current)
                    || !current.path("archived").equals(expected.path("rule").path("archived"))
                    || !current.path("deleted").equals(expected.path("rule").path("deleted"))) throw conflict("AB 规则与换源结果不一致，请核实原操作");
            boolean rssConfirmed=false;
            for(JsonNode feed:ab.read("rss")) if(feed.path("id").asInt()==applied.path("rss_id").asInt()
                    && feed.path("enabled").asBoolean()==expected.path("rss").path("enabled").asBoolean()
                    && change.newIntent().rssUrl().equals(feed.path("url").asText())
                    && change.payload().path("replacement").path("parser").asText().equals(feed.path("parser").asText())) rssConfirmed=true;
            if(!rssConfirmed)throw conflict("RSS 条目尚未核实，请续接原操作");
            bindings.finishRssChange(change);changes.confirmed(operationId);
            return response(change,"CONFIRMED","RSS 已保存；原规则、启用状态和历史保留，后续按原轮询处理");
        } catch(AutoBangumiClient.ApiFailure failure) {
            throw conflict("正在核实换源结果，暂不提交补集");
        } catch(org.springframework.dao.DuplicateKeyException occupied) {
            throw conflict("该规则或 RSS 已有操作，请核实原操作");
        }
    }
    private Preview response(AnimeFollowRssChanges.Change c,String status,String message) {
        return new Preview(c.operationId(),c.ruleId(),status,URI.create(c.newIntent().rssUrl()).getHost(),c.newIntent().groupName(),message,null,null);
    }
    static String validateUrl(String value) {
        try {
            if(value==null || value.isBlank() || value.length()>4096)throw new IllegalArgumentException();
            URI uri=URI.create(value.strip());
            if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) || uri.getHost()==null
                    || uri.getUserInfo()!=null || uri.getFragment()!=null || uri.getPort()>65535)throw new IllegalArgumentException();
            return uri.toString();
        } catch(IllegalArgumentException invalid) {throw new BusinessException(ErrorCode.BAD_REQUEST,"RSS 地址必须是无账号信息的 HTTP / HTTPS 地址");}
    }
    private BusinessException bad(String message) {return new BusinessException(ErrorCode.BAD_REQUEST,message);}
    private BusinessException conflict(String message) {return new BusinessException(ErrorCode.CONFLICT,message,HttpStatus.CONFLICT);}
    @Schema(description="换源选择：搜索候选引用或手动 RSS 二选一")
    public record Selection(@JsonProperty("candidate_ref") String candidateRef,@JsonProperty("rss_url") String rssUrl,String parser) {}
    public record Preview(@JsonProperty("operation_id") String operationId,@JsonProperty("rule_id") int ruleId,
                          String status,@JsonProperty("rss_url") String rssUrl,String group,String message,
                          @Schema(nullable=true,description="仅预览返回实际资源") AnimeBackfillPreview.Plan plan,
                          @Schema(nullable=true,description="仅保存并补集返回提交结果") AnimeFollowBackfill.Batch batch) {}
}
