package dev.aikido.agent_api.storage;

import static dev.aikido.agent_api.background.cloud.api.events.DetectedAttack.createAPIEvent;

import dev.aikido.agent_api.background.cloud.api.events.APIEvent;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import dev.aikido.agent_api.vulnerabilities.Attack;
import java.util.ArrayDeque;
import java.util.Queue;

public final class AttackQueue {
    private static final Logger logger = LogManager.getLogger(AttackQueue.class);
    // Keeps memory bounded when our API is slow or down. add() drops new events when the queue is full.
    private static final int MAX_QUEUE_SIZE = 100;
    private static final int MAX_BETA_QUEUE_SIZE = 10;
    private static final Object queueLock = new Object();
    private static final Queue<APIEvent> queue = new ArrayDeque<>();
    private static final Queue<APIEvent> betaQueue = new ArrayDeque<>();

    private AttackQueue() {}

    public static void attackDetected(Attack attack, ContextObject context) {
        boolean blocked = ServiceConfigStore.getConfig().isBlockingEnabled();
        // increment statistics
        StatisticsStore.incrementAttacksDetected(attack.operation);
        if (blocked) {
            StatisticsStore.incrementAttacksBlocked(attack.operation); // Also increment blocked attacks.
        }

        // we want to log the attack at this stage, to make sure that even if it is only detected, we still see logs
        String blockingMode = "detected";
        if (blocked) {
            blockingMode = "blocked";
        }
        logger.error(
                "%s attack %s: operation=%s, source=%s", attack.kind, blockingMode, attack.operation, attack.source);
        System.err.println(
                attack); // we print out the JSON using System.err so that it is not prefixed by another string.

        // generate attack API event
        APIEvent detectedAttack = createAPIEvent(attack, context, blocked);
        add(detectedAttack);
    }

    public static void add(APIEvent attack) {
        synchronized (queueLock) {
            if (queue.size() < MAX_QUEUE_SIZE) {
                queue.add(attack);
                queueLock.notifyAll();
                return;
            }
        }
        logger.debug("Failed to add attack to queue: %s", attack);
    }

    public static void addBetaReport(APIEvent report) {
        synchronized (queueLock) {
            if (betaQueue.size() < MAX_BETA_QUEUE_SIZE) {
                betaQueue.add(report);
                queueLock.notifyAll();
            }
        }
    }

    public static APIEvent get() throws InterruptedException {
        synchronized (queueLock) {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            while (queue.isEmpty() && betaQueue.isEmpty()) {
                queueLock.wait();
            }
            // Beta reports must not delay draining regular events already waiting in the queue.
            return queue.isEmpty() ? betaQueue.remove() : queue.remove();
        }
    }

    public static int getSize() {
        synchronized (queueLock) {
            return queue.size() + betaQueue.size();
        }
    }

    public static void clear() {
        synchronized (queueLock) {
            queue.clear();
            betaQueue.clear();
        }
    }
}
