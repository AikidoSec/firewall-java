package dev.aikido.agent_api.api_discovery;

import static dev.aikido.agent_api.api_discovery.DataSchemaGenerator.getDataSchema;
import static dev.aikido.agent_api.api_discovery.GetAuthTypes.getAuthTypes;
import static dev.aikido.agent_api.api_discovery.GetBodyDataType.getBodyDataType;

import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.util.List;
import java.util.Map;

public final class GetApiInfo {
    private GetApiInfo() {}

    private static final Logger logger = LogManager.getLogger(GetApiInfo.class);

    public static APISpec getApiInfo(ContextObject context) {
        try {
            return new APISpec(getBodyInfo(context), getQueryInfo(context), getAuthTypes(context));
        } catch (Throwable e) {
            logger.trace(e);
        }
        return null;
    }

    private static APISpec.Body getBodyInfo(ContextObject context) {
        String dataType = getBodyDataType(context.getHeader("content-type"));
        if (dataType == null) {
            return null;
        }
        Object body = context.getBodyForApiDiscovery(dataType);
        return body == null ? null : new APISpec.Body(getDataSchema(body), dataType);
    }

    private static DataSchemaItem getQueryInfo(ContextObject context) {
        Map<String, List<String>> query = context.getQuery();
        if (query != null && !query.isEmpty()) {
            return getDataSchema(query);
        }
        return null;
    }
}
