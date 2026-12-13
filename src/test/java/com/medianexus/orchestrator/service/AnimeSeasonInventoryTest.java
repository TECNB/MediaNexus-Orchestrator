package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnimeSeasonInventoryTest {
    private HttpServer server;
    private AnimeSeasonInventory inventory;
    private String episodes = """
            {"TotalRecordCount":5,"Items":[
            {"Type":"Episode","Id":"1","ParentIndexNumber":1,"IndexNumber":1,"IndexNumberEnd":24,"Path":"old"},
            {"Type":"Episode","Id":"2","ParentIndexNumber":2,"IndexNumber":1,"IndexNumberEnd":10,"Path":"current"},
            {"Type":"Episode","Id":"3","ParentIndexNumber":0,"IndexNumber":11,"Path":"special"},
            {"Type":"Episode","Id":"4","ParentIndexNumber":2,"IndexNumber":11,"IsMissing":true},
            {"Type":"Episode","Id":"5","ParentIndexNumber":2,"IndexNumber":12,"LocationType":"Virtual"}]}
            """;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/Items", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String body = query.contains("IncludeItemTypes=Series") ? """
                    {"TotalRecordCount":2,"Items":[
                    {"Type":"Series","Id":"a","ProviderIds":{"Tmdb":"126437"}},
                    {"Type":"Series","Id":"b","ProviderIds":{"Tmdb":"126437"}}]}
                    """ : episodes;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test");
        properties.setTimeout(Duration.ofSeconds(2));
        inventory = new AnimeSeasonInventory(new EmbyClient(properties, new ObjectMapper()));
    }

    @AfterEach void close() { server.stop(0); }

    @Test void mergesDuplicateLibrariesForAoAshiSeasonTwo() {
        var snapshot = inventory.check(126437, 2);
        assertThat(snapshot.status()).isEqualTo("VERIFIED");
        assertThat(snapshot.episodes()).containsExactly(1,2,3,4,5,6,7,8,9,10);
        assertThat(OffsetDateTime.parse(snapshot.checkedAt())).isNotNull();
    }

    @Test void embyMayReturnBothMatchedLibrariesUnderEitherSeriesParent() {
        episodes = """
                {"TotalRecordCount":2,"Items":[
                {"Type":"Episode","Id":"1","SeriesId":"a","ParentIndexNumber":2,"IndexNumber":1,"IndexNumberEnd":9,"Path":"A"},
                {"Type":"Episode","Id":"2","SeriesId":"b","ParentIndexNumber":2,"IndexNumber":10,"Path":"B"}]}
                """;
        assertThat(inventory.check(126437,2).episodes()).containsExactly(1,2,3,4,5,6,7,8,9,10);
        episodes = episodes.replace("\"SeriesId\":\"b\"", "\"SeriesId\":\"unverified\"");
        assertThat(inventory.check(126437,2).status()).isEqualTo("AMBIGUOUS");
    }

    @Test void incompleteAndAmbiguousResponsesDoNotBecomeEmptyStock() {
        episodes = "{\"TotalRecordCount\":0,\"Items\":[]}";
        assertThat(inventory.check(126437,2).episodes()).isEmpty();
        episodes = "{\"TotalRecordCount\":1,\"Items\":[]}";
        var failed = inventory.check(126437,2);
        assertThat(failed.status()).isEqualTo("UNAVAILABLE");
        assertThat(failed.episodes()).isNull();
        episodes = """
                {"TotalRecordCount":1,"Items":[{"Type":"Episode","Id":"6","ParentIndexNumber":2,
                "IndexNumber":10,"IndexNumberEnd":9,"Path":"conflict"}]}
                """;
        assertThat(inventory.check(126437,2).status()).isEqualTo("AMBIGUOUS");
        assertThat(inventory.check(0,2).status()).isEqualTo("UNBOUND");
    }
}
