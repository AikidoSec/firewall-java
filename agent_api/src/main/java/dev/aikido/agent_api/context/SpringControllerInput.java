package dev.aikido.agent_api.context;

public interface SpringControllerInput {
    void setBody(Object body);

    void setBodyElement(String key, Object value);

    void setParameter(String key, String value);
}
