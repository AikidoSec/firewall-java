package dev.aikido.agent_api.storage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class JavaArtifactsStore {
    private static final int MAX_PENDING_ARTIFACTS = 5000;
    private static final int MAX_BATCH_ARTIFACTS = 1000;
    private static final Map<String, JavaArtifact> ARTIFACTS = new LinkedHashMap<>();

    private JavaArtifactsStore() {}

    public static synchronized void add(JavaArtifact artifact) {
        if (ARTIFACTS.size() < MAX_PENDING_ARTIFACTS) {
            ARTIFACTS.putIfAbsent(artifact.sha1(), artifact);
        }
    }

    public static synchronized List<JavaArtifact> nextBatch() {
        return ARTIFACTS.values().stream().limit(MAX_BATCH_ARTIFACTS).toList();
    }

    public static synchronized void acknowledge(List<JavaArtifact> batch) {
        for (JavaArtifact artifact : batch) {
            ARTIFACTS.remove(artifact.sha1(), artifact);
        }
    }
}
