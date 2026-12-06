package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.dto.bgm.BgmWishlistContract.IdentityInput;
import com.medianexus.orchestrator.integration.bangumi.BangumiClient;
import com.medianexus.orchestrator.integration.bangumi.BgmTmdbMappings;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AnimeMagnetSearchServiceIdentityTest {
    private final BangumiClient bangumi = mock(BangumiClient.class);
    private final BgmTmdbMappings mappings = mock(BgmTmdbMappings.class);
    private final AnimeMagnetSearchService service = new AnimeMagnetSearchService(bangumi, mappings);

    @Test void resolvesOnlyExplicitSeriesMapping() {
        when(mappings.find(Set.of(400602L))).thenReturn(Map.of(400602L, new IdentityInput("SERIES", 209867, 1)));
        assertThat(service.resolveTmdbId("400602")).isEqualTo(209867);
        when(mappings.find(Set.of(400602L))).thenReturn(Map.of(400602L, new IdentityInput("MOVIE", 209867, null)));
        assertThat(service.resolveTmdbId("400602")).isNull();
        assertThat(service.resolveTmdbId("not-an-id")).isNull();
    }
    @Test void mappingOutageDoesNotGuessMediaIdentity() {
        when(mappings.find(Set.of(400602L))).thenThrow(new BgmTmdbMappings.MappingUnavailableException(new java.io.IOException()));
        assertThat(service.resolveTmdbId("400602")).isNull();
    }
    @Test void searchesOfficialBangumiWithoutAniRss() throws Exception {
        when(bangumi.searchAnime("暗部")).thenReturn(new ObjectMapper().readTree("[{\"id\":123,\"name_cn\":\"某暗部的少女共栖\",\"name\":\"とある暗部\"}]"));
        assertThat(service.search("暗部").items()).hasSize(1);
        verifyNoInteractions(mappings);
    }
}
