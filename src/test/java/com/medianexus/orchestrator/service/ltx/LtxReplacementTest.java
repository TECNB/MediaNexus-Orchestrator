package com.medianexus.orchestrator.service.ltx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.medianexus.orchestrator.integration.javdb.JavdbMagnet;
import java.util.List;
import org.junit.jupiter.api.Test;

class LtxReplacementTest {

    @Test
    void choosesTheLargerSingleFileEd2kAndIgnoresMagnets() {
        var chosen = LtxReplacement.choose(List.of(
                magnet("magnet:?xt=urn:btih:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&dn=MIDV-186-LTX"),
                magnet("ed2k://|file|small-LTX.mp4|1000|aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa|/"),
                magnet("ed2k://|file|large-LTX.mp4|2000|bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb|/"),
                magnet("ed2k://|file|plain.mp4|9000|cccccccccccccccccccccccccccccccc|/")));
        assertThat(chosen).isPresent();
        assertThat(chosen.get().link().filename()).isEqualTo("large-LTX.mp4");
        assertThat(chosen.get().link().sizeBytes()).isEqualTo(2000);
    }

    @Test
    void rejectsAWindowThatOverlapsItself() {
        assertThatThrownBy(() -> LtxReplacement.settings(true, 30, 7))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(LtxReplacement.settings(false, 7, 30).weeklyDays()).isEqualTo(30);
    }

    @Test
    void mapsOnlyAPathInsideThePrefix() {
        assertThat(LtxReplacement.mapPrefix(
                "/srv/media/CloudNAS/PikPak/Media/Adult/a.mp4",
                "/srv/media/CloudNAS/PikPak",
                "/pikpak")).isEqualTo("/pikpak/Media/Adult/a.mp4");
        assertThat(LtxReplacement.mapPrefix("/quark/Media/a.mp4", "/pikpak", "/WebDAV")).isNull();
        assertThat(LtxReplacement.alreadyLtx("9.19/ACHJ-078-LTX")).isTrue();
        assertThat(LtxReplacement.alreadyLtx("9.19/ACHJ-078-U")).isFalse();
    }

    private static JavdbMagnet magnet(String url) {
        return new JavdbMagnet(url, url, "hash", 1L, false, false, List.of(), "test");
    }
}
