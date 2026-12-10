package dev.aikido.agent.wrappers.spring;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;

record SpringRequestSnapshot(ContextObject context, boolean bypassed) {
    static SpringRequestSnapshot capture() {
        if (Context.isBypassed()) {
            return new SpringRequestSnapshot(null, true);
        }
        ContextObject context = Context.get();
        if (context instanceof SpringMVCContextObject mvc) {
            return new SpringRequestSnapshot(mvc.copyForAsyncTask(), false);
        }
        if (context instanceof SpringWebfluxContextObject webflux) {
            return new SpringRequestSnapshot(webflux.copyForAsyncTask(), false);
        }
        return null;
    }

    Runnable open() {
        return Context.openAsyncScope(context, bypassed);
    }
}
