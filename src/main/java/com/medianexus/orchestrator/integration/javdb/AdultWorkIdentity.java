package com.medianexus.orchestrator.integration.javdb;

import java.util.LinkedHashSet;
import java.util.Set;

/** 只由链接和正片路径确定番号。字幕可以否决匹配，不能单独为无番号正片命名。 */
public final class AdultWorkIdentity {
    private final Set<String> codes = new LinkedHashSet<>();
    private boolean conflict;

    public void include(String declaration) {
        var parsed = JavdbEdition.declarations(declaration);
        codes.addAll(parsed.codes());
        conflict |= parsed.conflict() || codes.size() > 1;
    }

    public String uniqueCode() {
        return conflict || codes.isEmpty() ? null : codes.iterator().next();
    }

    public boolean conflicting() {
        return conflict;
    }
}
