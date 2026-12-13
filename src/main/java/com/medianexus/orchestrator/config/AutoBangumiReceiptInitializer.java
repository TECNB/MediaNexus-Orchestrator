package com.medianexus.orchestrator.config;

import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

@Component
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE)
@DependsOn("databaseInitializer")
public class AutoBangumiReceiptInitializer implements ApplicationRunner {
    private final AutoBangumiReceiptMapper receipts;
    private volatile boolean ready;
    private volatile boolean accepting;
    public AutoBangumiReceiptInitializer(AutoBangumiReceiptMapper receipts) { this.receipts = receipts; }
    @Override public void run(ApplicationArguments arguments) { receipts.createTableIfNotExists(); receipts.createAttempts(); ready = true; }
    public boolean isReady() { return ready; }
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE)
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void applicationReady() { accepting = true; }
    public boolean isAccepting() { return ready && accepting; }
}
