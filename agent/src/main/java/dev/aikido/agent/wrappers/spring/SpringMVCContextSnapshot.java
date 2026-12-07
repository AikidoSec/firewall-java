package dev.aikido.agent.wrappers.spring;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;

record SpringMVCContextSnapshot(SpringMVCContextObject context, boolean bypassed) {
    static SpringMVCContextSnapshot capture() {
        if (Context.isBypassed()) {
            return new SpringMVCContextSnapshot(null, true);
        }
        return Context.get() instanceof SpringMVCContextObject context
                ? new SpringMVCContextSnapshot(context.copyForAsyncTask(), false)
                : null;
    }

    Runnable open() {
        return Context.openAsyncScope(context, bypassed);
    }
}
