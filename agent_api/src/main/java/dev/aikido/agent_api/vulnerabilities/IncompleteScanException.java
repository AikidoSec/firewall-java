package dev.aikido.agent_api.vulnerabilities;

public final class IncompleteScanException extends AikidoException {
    public IncompleteScanException() {
        super("Aikido Zen has blocked an operation because the vulnerability scan could not complete");
    }
}
