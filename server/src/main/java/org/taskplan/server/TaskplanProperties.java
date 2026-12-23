package org.taskplan.server;

import java.nio.file.Path;
import java.time.ZoneId;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Server settings under the {@code taskplan.*} prefix.
 *
 * @param dataDir directory of the file storage backend (event log and snapshots)
 * @param ids id generation settings
 */
@ConfigurationProperties("taskplan")
public record TaskplanProperties(
        @DefaultValue(".taskplan-data") Path dataDir,
        @DefaultValue Ids ids) {

    /**
     * Day-based id settings (PRD.md, Id scheme).
     *
     * @param timezone IANA zone whose current date is the day part of new ids
     */
    public record Ids(@DefaultValue("UTC") ZoneId timezone) {}
}
