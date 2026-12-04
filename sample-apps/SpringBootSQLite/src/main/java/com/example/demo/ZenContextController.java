package com.example.demo;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.concurrent.Callable;

@RestController
@RequestMapping("/api/zen/context")
public class ZenContextController {
    @GetMapping
    public ContextStatus sync(@RequestParam("marker") String marker) {
        return inspectContext(marker);
    }

    @GetMapping("/async")
    public Callable<ContextStatus> async(@RequestParam("marker") String marker) {
        return () -> inspectContext(marker);
    }

    private ContextStatus inspectContext(String marker) {
        ContextObject context = Context.get();
        boolean markerMatches = context != null
                && context.getQuery().getOrDefault("marker", List.of()).contains(marker);
        return new ContextStatus(Thread.currentThread().getName(), context != null, markerMatches);
    }

    public record ContextStatus(String thread, boolean contextPresent, boolean markerMatches) {}
}
