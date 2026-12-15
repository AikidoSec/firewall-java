package dev.aikido.agent_api.vulnerabilities;

import static dev.aikido.agent_api.helpers.ShouldBlockHelper.shouldBlock;
import static dev.aikido.agent_api.helpers.StackTrace.getCurrentStackTrace;
import static dev.aikido.agent_api.storage.AttackQueue.attackDetected;
import static dev.aikido.agent_api.vulnerabilities.SkipVulnerabilityScanDecider.shouldSkipVulnerabilityScan;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.util.Map;
import java.util.Optional;

public final class Scanner {
    private Scanner() {}

    private static final Logger logger = LogManager.getLogger(Scanner.class);

    public static void scanForGivenVulnerability(
            Vulnerabilities.Vulnerability vulnerability, String operation, String[] arguments) {
        Detector detector = vulnerability.getDetector();
        if (detector.returnEarly(arguments)) {
            return; // If input is in no way dangerous, do not loop oer user input
        }
        ContextObject ctx = Context.get();
        if (shouldSkipVulnerabilityScan(ctx)) {
            return; // Bypassed IPs, protection forced off, ...
        }
        Optional<AikidoException> exception = Optional.empty();
        try {
            Map<String, Extraction> stringsFromContext = new StringsFromContext(ctx).getExtractions();
            for (Map.Entry<String, Extraction> sourceEntry : stringsFromContext.entrySet()) {
                String source = sourceEntry.getKey();
                Extraction extraction = sourceEntry.getValue();
                for (String userInput : extraction.values()) {
                    // Run attack code :
                    Detector.DetectorResult detectorResult = detector.run(userInput, arguments);
                    if (!detectorResult.isDetectedAttack()) {
                        continue;
                    }
                    exception = Optional.of(detectorResult.getException());
                    String path = extraction.pathFor(userInput);
                    // Report attack :
                    attackDetected(
                            new Attack(
                                    operation,
                                    vulnerability,
                                    source,
                                    path,
                                    detectorResult.getMetadata(),
                                    userInput,
                                    getCurrentStackTrace(),
                                    ctx.getUser()),
                            ctx);
                    break;
                }
            }
        } catch (Throwable e) {
            logger.debug(e);
        }
        // Run throw code here so it does not get caught :
        if (exception.isPresent() && shouldBlock()) {
            throw exception.get();
        }
    }
}
