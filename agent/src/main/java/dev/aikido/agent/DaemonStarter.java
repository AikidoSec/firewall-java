package dev.aikido.agent;

import static dev.aikido.agent.helpers.AgentArgumentParser.parseAgentArgs;

import dev.aikido.agent_api.background.BackgroundProcess;
import dev.aikido.agent_api.helpers.env.Token;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.lang.instrument.Instrumentation;

public final class DaemonStarter {
    private DaemonStarter() {}

    private static final Logger logger = LogManager.getLogger(DaemonStarter.class);

    static void startDaemon(String agentArgs, Instrumentation instrumentation) {
        if ("daemon-disabled".equals(parseAgentArgs(agentArgs).get("mode"))) {
            logger.info("Running with background process disabled (mode: daemon-disabled)");
            return;
        }
        Token token = Token.fromEnv();
        if (token == null) {
            logger.info("Failed to start background process due to an invalid token");
            return;
        }
        try {
            PackageObserver.install(instrumentation);
        } catch (Throwable failure) {
            logger.warn("Could not install runtime package observer: %s", failure.toString());
        }
        BackgroundProcess backgroundProcess = new BackgroundProcess("main-background-process", token);
        backgroundProcess.setDaemon(true);
        Runtime.getRuntime().addShutdownHook(new Thread(backgroundProcess::shutdown, "zen-background-shutdown"));
        backgroundProcess.start();
    }
}
