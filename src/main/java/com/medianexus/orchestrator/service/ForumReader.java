package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.function.IntConsumer;

@Component
class ForumReader {
    static class SessionRequired extends RuntimeException {}
    static class AttachmentUnavailable extends RuntimeException {
        AttachmentUnavailable(String message){super(message);}
    }
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json;
    ForumReader(ObjectMapper json) {this.json=json;}

    private <T> T read(String route, long value, Class<T> type) {
        try {
            var request=HttpRequest.newBuilder(URI.create("http://oracle-forum95-browser:8788/"+route))
                    .header("Content-Type","text/plain").timeout(Duration.ofMinutes(2))
                    .POST(HttpRequest.BodyPublishers.ofString(Long.toString(value))).build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode()==401) throw new SessionRequired();
            if (response.statusCode()==424) throw new AttachmentUnavailable("TXT 附件需要单独验证，请稍后重试");
            if (response.statusCode()==410) throw new AttachmentUnavailable("TXT 附件地址返回 Not Found");
            if (response.statusCode()==408) throw new AttachmentUnavailable("TXT 附件未能保存，请核对后重试");
            if (response.statusCode()!=200) throw new IllegalStateException();
            return json.readValue(response.body(),type);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException();
        } catch (java.io.IOException e) { throw new IllegalStateException(); }
    }

    List<String> links(long tid) {return List.of(read("detail",tid,String[].class));}
    List<ForumRanking.Post> collect(LocalDate start, LocalDate end, IntConsumer progress) {
        var posts=new ArrayList<ForumRanking.Post>();
        LocalDate previous=LocalDate.MAX;
        for (int page=1;page<=200;page++) {
            progress.accept(page);
            var batch=read("list",page,ForumRanking.Post[].class);
            if (batch.length==0) throw new IllegalStateException();
            for (var p:batch) {
                LocalDate day=LocalDate.parse(p.day());
                if (day.isAfter(previous)) throw new IllegalStateException();
                previous=day;
                if (!day.isBefore(start) && !day.isAfter(end)) posts.add(p);
            }
            if (previous.isBefore(start)) return posts;
        }
        throw new IllegalStateException();
    }
}
