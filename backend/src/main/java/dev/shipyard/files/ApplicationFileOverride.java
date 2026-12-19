package dev.shipyard.files;

/** A persisted, Shipyard-local version of one supported build or startup file. */
public record ApplicationFileOverride(String applicationId, String path, String content, String updatedAt) {}
