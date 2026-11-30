package com.medianexus.orchestrator.service;

/** Collection covers that already carry「当日最佳」must not be rebuilt. */
public interface TelegramForwardPosterGuard {
    boolean isFrozen(String collectionId);
}
