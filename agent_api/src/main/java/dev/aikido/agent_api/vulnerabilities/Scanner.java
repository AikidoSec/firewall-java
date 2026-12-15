package dev.aikido.agent_api.vulnerabilities;

import static dev.aikido.agent_api.helpers.ShouldBlockHelper.shouldBlock;
import static dev.aikido.agent_api.helpers.StackTrace.getCurrentStackTrace;
import static dev.aikido.agent_api.storage.AttackQueue.attackDetected;
import static dev.aikido.agent_api.vulnerabilities.SkipVulnerabilityScanDecider.shouldSkipVulnerabilityScan;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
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
        boolean incomplete = false;
        try {
            Detector detector = vulnerability.getDetector();
            if (detector.returnEarly(arguments) || shouldSkipVulnerabilityScan(ctx)) {
                return;
            }
            StringsFromContext inputs = new StringsFromContext(ctx);
            incomplete = inputs.isIncomplete();
            if (incomplete) {
                logger.warn("Some request input could not be scanned for %s", operation);
            }
            for (Map.Entry<String, Map<String, String>> sourceEntry :
                    inputs.getAll().entrySet()) {
                String source = sourceEntry.getKey();
                for (Map.Entry<String, String> entry : sourceEntry.getValue().entrySet()) {
                    // Extract values :
                    String userInput = entry.getKey();
                    String path = entry.getValue();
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
            logger.warn(
                    "Vulnerability scan could not complete for %s: %s",
                    operation, e.getClass().getName());
            incomplete = ctx != null;
        }
        // Run throw code here so it does not get caught :
        if (exception == null && !incomplete) {
            return;
        }
        if (!shouldBlock()) {
            return;
        }
        if (exception != null) {
            throw exception;
        }
        throw new IncompleteScanException();
    }
}
