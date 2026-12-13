package com.medianexus.orchestrator.service;

public record MetadataResult(String id, String source, String name, String status, String detail, String code) {
    static MetadataResult telegram(String id, String name, String status, String detail) {
        return new MetadataResult(id, "Telegram", name, status, detail, null);
    }
}
