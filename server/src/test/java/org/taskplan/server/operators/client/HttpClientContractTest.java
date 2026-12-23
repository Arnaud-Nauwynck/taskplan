package org.taskplan.server.operators.client;

import org.taskplan.client.api.ApiClient;
import org.taskplan.server.TestDataDir;

/** {@link ClientContractTest} over HTTP, with the client library's {@code HttpApiClient}. */
class HttpClientContractTest extends ClientContractTest {

    @Override
    ApiClient createClient() {
        return org.taskplan.client.http.HttpApiClient.builder("http://localhost:" + port)
                .token(TestDataDir.ADMIN_TOKEN)
                .build();
    }
}
