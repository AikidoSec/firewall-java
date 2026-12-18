package dev.aikido.agent_api.vulnerabilities.attack_wave_detection;

import static dev.aikido.agent_api.vulnerabilities.attack_wave_detection.MethodChecker.isWebScanMethod;
import static dev.aikido.agent_api.vulnerabilities.attack_wave_detection.PathChecker.isWebScanPath;
import static dev.aikido.agent_api.vulnerabilities.attack_wave_detection.WebQueryParamChecker.queryParamsContainDangerousPayload;

import dev.aikido.agent_api.context.ContextObject;

public final class WebScanDetector {
    private WebScanDetector() {}

    public static boolean isWebScanner(ContextObject ctx, int statusCode) {
        String method = ctx.getRequestMethod();
        if (method != null && isWebScanMethod(method)) {
            return true;
        }

        String route = ctx.getRoute();
        if (route != null && isWebScanPath(route, statusCode, ctx.getUrl())) {
            return true;
        }

        if (queryParamsContainDangerousPayload(ctx.getQuery())) {
            return true;
        }

        return false;
    }
}
