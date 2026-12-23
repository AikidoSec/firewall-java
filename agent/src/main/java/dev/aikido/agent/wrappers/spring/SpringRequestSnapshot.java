package dev.aikido.agent.wrappers.spring;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.PropagatedRequest;

record SpringRequestSnapshot(ContextObject context, boolean bypassed) {
    static SpringRequestSnapshot capture() {
        if (Context.isBypassed()) {
            return new SpringRequestSnapshot(null, true);
        }
        if (Context.get() instanceof PropagatedRequest request) {
            return new SpringRequestSnapshot(request.copyForAsyncTask(), false);
        }
        return null;
    }

    Runnable open() {
        return Context.openAsyncScope(context, bypassed);
    }
}
