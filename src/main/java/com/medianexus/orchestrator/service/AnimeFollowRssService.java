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
    public AnimeFollowRssService(AuthService auth,AutoBangumiClient ab,AnimeFollowService follow,
                                 AutoBangumiBindingRegistry bindings,AnimeFollowRssChanges changes,ObjectMapper json) {
        this.auth=auth;this.ab=ab;this.follow=follow;this.bindings=bindings;this.changes=changes;this.json=json;
    }

    public synchronized Preview preview(int ruleId,Selection request) {
        var owner=auth.requireAdminUser();
        if (changes.pending(ruleId)!=null) throw conflict("该规则上次换源结果待核实，请先续接原操作");
        JsonNode rule=bindings.inspectRule(ruleId);
        var previous=bindings.intentForRule(rule,owner.getId());
        ObjectNode replacement=json.createObjectNode();
        String url,parser;
        if (request.candidateRef()!=null && !request.candidateRef().isBlank()) {
            if (request.rssUrl()!=null && !request.rssUrl().isBlank()) throw bad("搜索候选与手动链接只能选择一种");
            ObjectNode candidate=follow.replacementCandidate(request.candidateRef(),owner.getId());
            String name=candidate.path("official_title").asText();
            if (!(normalized(name).equals(normalized(previous.title())) || normalized(name).equals(normalized(previous.originalTitle()))
                    || normalized(name).equals(normalized(rule.path("official_title").asText()))))
                throw bad("候选与当前作品不同，请选择同一番剧的来源");
            int mapped=candidate.path("season").asInt()+candidate.path("season_offset").asInt();
            if (mapped!=previous.season() || candidate.path("episode_offset").asInt()!=previous.episodeOffset())
                throw bad("候选季度或集号偏移与原订阅不同，未修改原规则");
            url=candidate.path("rss_link").asText();
            for(String field:List.of("group_name","title_raw","dpi","subtitle","source")) replacement.set(field,candidate.path(field).isMissingNode()?json.nullNode():candidate.get(field));
            parser=url.contains("mikanani.me/") || url.contains("mikanime.tv/")?"mikan":"parser";
        } else {
            url=request.rssUrl();parser=request.parser();
            if (!Set.of("mikan","tmdb","parser").contains(parser==null?"":parser)) throw bad("请选择 RSS 解析方式");
            for(String field:List.of("group_name","title_raw","dpi","subtitle","source")) replacement.set(field,rule.path(field).isMissingNode()?json.nullNode():rule.get(field));
        }
        url=validateUrl(url);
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
        changes.reserve(new AnimeFollowRssChanges.Change(operation,ruleId,owner.getId(),payload,previous,next,"PREVIEW"));
        return new Preview(operation,ruleId,"PREVIEW",url,next.groupName(),"预览已生成；确认后只更新来源，保留当前启用状态、作品季度和历史");
    }

    public synchronized Preview confirm(String operationId) {
        var user=auth.requireAdminUser();
        var change=changes.get(UUID.fromString(operationId).toString());
        if(change==null || change.ownerId()!=user.getId()) throw bad("换源操作不存在");
        if("CONFIRMED".equals(change.status())) return response(change,"CONFIRMED","RSS 已保存，原规则与历史保留");
        if("CANCELLED".equals(change.status())) return response(change,"CANCELLED","原规则或 RSS 已变化，未覆盖；请刷新后重新预览");
        try {
            changes.sending(operationId);
            JsonNode applied=ab.rssOperation(operationId);
            if(applied==null) {
                try { bindings.requireRssAvailable(change.oldIntent(),change.newIntent(),change.ruleId()); }
                catch(org.springframework.web.server.ResponseStatusException occupied) {
                    changes.cancelled(operationId);
                    return response(change,"CANCELLED","新 RSS 已被其他规则绑定，请重新选择来源");
                }
                bindings.recordRuleIntent(change.ruleId(),change.oldIntent());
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
            if(!bindings.matches(change.newIntent(),current)) throw conflict("AB 规则与换源结果不一致，请核实原操作");
            boolean rssConfirmed=false;
            for(JsonNode feed:ab.read("rss")) if(feed.path("id").asInt()==applied.path("rss_id").asInt()
                    && change.newIntent().rssUrl().equals(feed.path("url").asText())
                    && change.payload().path("replacement").path("parser").asText().equals(feed.path("parser").asText())) rssConfirmed=true;
            if(!rssConfirmed)throw conflict("RSS 条目尚未核实，请续接原操作");
            bindings.finishRssChange(change);changes.confirmed(operationId);
            return response(change,"CONFIRMED","RSS 已保存；原规则、启用状态和历史保留，后续按原轮询处理");
        } catch(AutoBangumiClient.ApiFailure failure) {
            throw conflict("换源结果待核实；请使用当前操作继续确认，不会新建订阅");
        } catch(org.springframework.dao.DuplicateKeyException occupied) {
            throw conflict("该规则或 RSS 已有操作，请核实原操作");
        }
    }
    private Preview response(AnimeFollowRssChanges.Change c,String status,String message) {
        return new Preview(c.operationId(),c.ruleId(),status,c.newIntent().rssUrl(),c.newIntent().groupName(),message);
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
    private String normalized(String value) { return java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFKC).replaceAll("[\\p{P}\\p{Z}\\s]","").toLowerCase(Locale.ROOT); }
    private BusinessException bad(String message) {return new BusinessException(ErrorCode.BAD_REQUEST,message);}
    private BusinessException conflict(String message) {return new BusinessException(ErrorCode.CONFLICT,message,HttpStatus.CONFLICT);}
    @Schema(description="换源选择：搜索候选引用或手动 RSS 二选一")
    public record Selection(@JsonProperty("candidate_ref") String candidateRef,@JsonProperty("rss_url") String rssUrl,String parser) {}
    public record Preview(@JsonProperty("operation_id") String operationId,@JsonProperty("rule_id") int ruleId,
                          String status,@JsonProperty("rss_url") String rssUrl,String group,String message) {}
}
