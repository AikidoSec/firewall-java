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

public final class Scanner {
    private Scanner() {}

    private static final Logger logger = LogManager.getLogger(Scanner.class);

    public static void scanForGivenVulnerability(
            Vulnerabilities.Vulnerability vulnerability, String operation, String[] arguments) {
        ContextObject ctx = Context.get();
        AikidoException exception = null;
        boolean extractionOverflow = false;
        try {
            Detector detector = vulnerability.getDetector();
            if (detector.returnEarly(arguments) || shouldSkipVulnerabilityScan(ctx)) {
                return;
            }
            StringsFromContext inputs = new StringsFromContext(ctx);
            extractionOverflow = inputs.hadStackOverflow();
            inputs.reportDeepNesting(operation, ctx);
            for (Map.Entry<String, Extraction> sourceEntry :
                    inputs.getExtractions().entrySet()) {
                String source = sourceEntry.getKey();
                Extraction extraction = sourceEntry.getValue();
                for (String userInput : extraction.values()) {
                    // Run attack code :
                    Detector.DetectorResult detectorResult = detector.run(userInput, arguments);
                    if (!detectorResult.isDetectedAttack()) {
                        continue;
                    }
                    exception = detectorResult.getException();
                    attackDetected(
                            new Attack(
                                    operation,
                                    vulnerability,
                                    source,
                                    extraction.pathFor(userInput),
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
        if (exception == null && !extractionOverflow) {
            return;
        }
        if (!shouldBlock()) {
            return;
        }
        if (exception != null) {
            throw exception;
        }
        logger.warn("Blocked %s because request input extraction ran out of stack space", operation);
        throw new IncompleteScanException();
    }
}
