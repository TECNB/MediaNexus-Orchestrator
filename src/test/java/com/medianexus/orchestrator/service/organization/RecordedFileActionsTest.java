package com.medianexus.orchestrator.service.organization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RecordedFileActionsTest {
    @Test void failedConfirmationLeavesOnlyObservationEvenWithImmutableSnapshot() {
        var trace = new ArrayList<String>();
        var actions = new RecordedFileActions(Map.of(), (key, state) -> trace.add(state.name()));
        Runnable write = () -> trace.add("write");
        Runnable verify = () -> trace.add("read");
        assertThatThrownBy(() -> actions.execute("move", write, () -> {
            throw new IllegalStateException("not visible");
        })).hasMessage("not visible");
        actions.execute("move", write, verify);
        actions.execute("move", write, verify);
        assertThatThrownBy(() -> actions.start("move", write)).isInstanceOf(IllegalStateException.class);
        assertThat(trace).containsExactly("SENT", "write", "read", "DONE", "read");
    }

    @Test void lostCompletionCommitNeverGrantsAnotherWrite() {
        var trace = new ArrayList<String>();
        var actions = new RecordedFileActions(Map.of(), (key, state) -> {
            trace.add(state.name());
            if (state == ActionState.DONE) throw new IllegalStateException("lost commit");
        });
        Runnable write = () -> trace.add("write");
        Runnable verify = () -> trace.add("read");
        assertThatThrownBy(() -> actions.execute("delete", write, verify)).hasMessage("lost commit");
        var resumed = new RecordedFileActions(Map.of("delete", ActionState.SENT), (key, state) -> trace.add(state.name()));
        resumed.execute("delete", write, verify);
        assertThat(trace).containsExactly("SENT", "write", "read", "DONE", "read", "DONE");
    }
}
