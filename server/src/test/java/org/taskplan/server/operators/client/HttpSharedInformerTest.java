package org.taskplan.server.operators.client;

import java.net.http.HttpClient;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.security.Principal;

/**
 * The informer suite of {@link SharedInformerTest} against {@link HttpApiClient}, as the bootstrap admin (the break-glass
 * principal the in-process suite runs as), so HTTP and in-process clients pass the same tests.
 */
class HttpSharedInformerTest extends SharedInformerTest {

    @Override
    protected ApiClient operatorClient(Principal principal) {
        return new HttpApiClient("http://localhost:" + port, TestDataDir.ADMIN_TOKEN, HttpClient.newHttpClient());
    }
}
