package com.medianexus.orchestrator.service.organization;

import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import java.util.HashMap;
import java.util.Map;

/** 一次整理执行中的文件断点。仅在意图提交后写入，回执不能代替结果核实。 */
public final class RecordedFileActions {
    private final Map<String, ActionState> states;
    private final Checkpoint checkpoint;

    public RecordedFileActions(Map<String, ActionState> recorded, Checkpoint checkpoint) {
        // 调用方可能交付不可变快照，不能依靠 checkpoint 回写传入的 Map 来防重。
        this.states = new HashMap<>(recorded);
        this.checkpoint = checkpoint;
    }

    public boolean unregistered(String key) {
        return !states.containsKey(key);
    }

    public void execute(String key, Runnable write, Runnable verify) {
        if (unregistered(key)) {
            start(key, () -> {
                write.run();
                verify.run();
            });
        } else {
            confirm(key, verify);
        }
    }

    /** 批量发布在回执丢失时也会核实双端，故将写入和核实视为一次不可重放的尝试。 */
    public void start(String key, Runnable writeAndVerify) {
        if (!unregistered(key)) throw new IllegalStateException("文件操作已经登记，禁止重复写入");
        checkpoint.save(key, ActionState.SENT);
        states.put(key, ActionState.SENT);
        confirm(key, writeAndVerify);
    }

    public void confirm(String key, Runnable verify) {
        verify.run();
        if (states.get(key) == ActionState.DONE) return;
        checkpoint.save(key, ActionState.DONE);
        states.put(key, ActionState.DONE);
    }
}
