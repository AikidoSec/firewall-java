package dev.aikido.agent_api.context;

public interface PropagatedRequest {
    ContextObject copyForAsyncTask();
}
