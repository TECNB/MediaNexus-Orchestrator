package com.medianexus.orchestrator.integration.emby;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EmbyReplacementTest {
    private final AtomicReference<String> response = new AtomicReference<>();
    private final AtomicReference<String> query = new AtomicReference<>();
    private HttpServer server;
    private EmbyClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/Items", exchange -> {
            query.set(exchange.getRequestURI().getQuery());
            byte[] body = response.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        EmbyProperties properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test");
        properties.setTimeout(Duration.ofSeconds(2));
        client = new EmbyClient(properties, new ObjectMapper());
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void requiresCompleteExactProviderEvidenceBeforeConcludingAbsenceOrReplacement() {
        response.set("{\"Items\":[],\"TotalRecordCount\":0}");
        assertThat(client.replacementMovies(42)).isEmpty();
        assertThat(query.get()).contains("AnyProviderIdEquals=tmdb.42", "IncludeItemTypes=Movie", "Recursive=true");
        String movie = """
                {"Items":[{"Id":"m","Type":"Movie","Path":"/film.strm","ProviderIds":{"Tmdb":"42"},
                "MediaSources":[{"Path":"/film.mkv"}]}],"TotalRecordCount":1}
                """;
        response.set(movie);
        assertThat(client.replacementMovies(42)).containsExactly(
                new EmbyClient.ReplacementItem("m", "/film.strm", null, null, List.of("/film.mkv")));
        for (String malformed : List.of("{}", "{\"Items\":[]}", "{\"TotalRecordCount\":0}",
                "{\"Items\":[],\"TotalRecordCount\":1}", movie.replace("Count\":1", "Count\":2"),
                movie.replace("42", "43"), movie.replace("Tmdb", "Imdb"), movie.replace("Movie", "Series"),
                movie.replace("MediaSources", "Other"))) {
            response.set(malformed);
            assertThatThrownBy(() -> client.replacementMovies(42)).isInstanceOf(EmbyClientException.class);
        }
    }

    @Test
    void requiresExactParentAndCompleteSeasonAndEpisodeNumbers() {
        response.set("""
                {"Items":[{"Id":"s","Type":"Season","ParentId":"show","Path":"/season","IndexNumber":2}],"TotalRecordCount":1}
                """);
        assertThat(client.replacementSeasons("show").get(0).index()).isEqualTo(2);
        assertThatThrownBy(() -> client.replacementSeasons("other")).isInstanceOf(EmbyClientException.class);
        String episode = """
                {"Items":[{"Id":"ep","Type":"Episode","Path":"/season/e.strm","MediaSources":[{"Path":"/e.mkv"}],
                "ParentId":"s","ParentIndexNumber":2,"IndexNumber":4,"IndexNumberEnd":6}],"TotalRecordCount":1}
                """;
        response.set(episode);
        assertThat(client.replacementEpisodes("s", 2).get(0).end()).isEqualTo(6);
        assertThatThrownBy(() -> client.replacementEpisodes("s", 3)).isInstanceOf(EmbyClientException.class);
        response.set(episode.replace("Count\":1", "Count\":20"));
        assertThatThrownBy(() -> client.replacementEpisodes("s", 2)).isInstanceOf(EmbyClientException.class);
    }

    @Test void mergedSeasonsAllowOnlyKnownSiblingParents() {
        response.set("""
                {"Items":[{"Id":"s","Type":"Season","ParentId":"peer","Path":"/season","IndexNumber":1}],"TotalRecordCount":1}
                """);
        var parents = java.util.Set.of("show", "peer");
        assertThat(client.replacementSeasons("show", parents)).hasSize(1);
        assertThatThrownBy(() -> client.replacementSeasons("show", java.util.Set.of("show")))
                .isInstanceOf(EmbyClientException.class);
    }
}
