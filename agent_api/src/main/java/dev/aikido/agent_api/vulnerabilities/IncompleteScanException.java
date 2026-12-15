package dev.aikido.agent_api.vulnerabilities;

public final class IncompleteScanException extends AikidoException {
    public IncompleteScanException() {
        super("Aikido Zen blocked an operation because request input extraction ran out of stack space");
    }
}
