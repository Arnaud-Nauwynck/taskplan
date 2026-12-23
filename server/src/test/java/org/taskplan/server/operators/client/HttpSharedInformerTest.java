package org.taskplan.server.operators.client;

import java.net.http.HttpClient;
import org.junit.jupiter.api.Disabled;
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

    /** Needs a subtree list or watch, which REST does not offer yet (follow-up bead of taskplan-6e7.11). */
    @Override
    @Disabled("no REST subtree parameter yet: see the follow-up bead of taskplan-6e7.11")
    void subtreeInformerSeesObjectsOfSubPlansInListAndWatch() {}
}
