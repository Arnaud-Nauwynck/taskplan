package org.taskplan.server.api;

import org.taskplan.server.core.WriteContext;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;

/** Who the request in progress is, and who it writes as. */
final class RequestActor {

    /** Principal recorded on writes made outside an authenticated request. */
    static final String ANONYMOUS = "anonymous";

    private RequestActor() {}

    /** The principal of the request in progress (its {@code kind:name} id), or {@link #ANONYMOUS} outside a request. */
    static String actor() {
        if (impersonating()) {
            return WriteContext.CURRENT.get().actor();
        }
        return authenticated();
    }

    /** The authenticated principal, which authorization and admission judge even when it writes as another actor. */
    static String authenticated() {
        return Principals.current().map(Principal::id).orElse(ANONYMOUS);
    }

    static boolean impersonating() {
        return WriteContext.CURRENT.isBound() && WriteContext.CURRENT.get().impersonatedBy() != null;
    }
}
