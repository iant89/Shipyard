package dev.shipyard.deployments;

/** IDE is retained so deployment history from older installations remains readable. */
public enum DeploymentSource { MANUAL, WEBHOOK, API, IDE, SCHEDULED, SYSTEM }
