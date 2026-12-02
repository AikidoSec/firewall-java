package utils;

import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;

import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApi;
import dev.aikido.agent_api.helpers.UnixTimeMS;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import java.util.List;

public class EmptyAPIResponses {
    public static final APIResponse emptyAPIResponse = new APIResponse(
            true,
            "",
            UnixTimeMS.getUnixTimeMS(),
            List.of(),
            List.of(),
            List.of(),
            false,
            null,
            true,
            false,
            List.of(),
            0);
    public static final ReportingApi.APIListsResponse emptyAPIListsResponse =
            new ReportingApi.APIListsResponse(List.of(), List.of(), List.of(), null, null, List.of());

    public static void setEmptyConfigWithEndpointList(List<Endpoint> endpoints) {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true, "", getUnixTimeMS(), endpoints, List.of(), List.of(), false, null, true, false, List.of(), 0));
    }

    public static void setEmptyConfigWithEndpointListAndExcludedUsers(
            List<Endpoint> endpoints, List<String> excludedUserIds) {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                "",
                getUnixTimeMS(),
                endpoints,
                List.of(),
                List.of(),
                false,
                null,
                true,
                false,
                excludedUserIds,
                0));
    }
}
