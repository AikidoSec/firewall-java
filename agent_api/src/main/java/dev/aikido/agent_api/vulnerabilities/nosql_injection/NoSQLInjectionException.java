package dev.aikido.agent_api.vulnerabilities.nosql_injection;

import dev.aikido.agent_api.vulnerabilities.AikidoException;

public final class NoSQLInjectionException extends AikidoException {
    public NoSQLInjectionException() {
        super(generateDefaultMessage("NoSQL Injection"));
    }
}
