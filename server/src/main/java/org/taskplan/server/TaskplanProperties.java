package org.taskplan.server;

import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Server settings under the {@code taskplan.*} prefix.
 *
 * @param dataDir directory of the file storage backend (event log and snapshots)
 * @param ids id generation settings
 * @param watch watch stream settings
 */
@ConfigurationProperties("taskplan")
public record TaskplanProperties(
        @DefaultValue(".taskplan-data") Path dataDir,
        @DefaultValue Ids ids,
        @DefaultValue Watch watch) {

    /**
     * Day-based id settings (PRD.md, Id scheme).
     *
     * @param timezone IANA zone whose current date is the day part of new ids
     */
    public record Ids(@DefaultValue("UTC") ZoneId timezone) {}

    /**
     * Watch settings (PRD-technical.md, Watch implementation).
     *
     * @param ringCapacity recent events kept in memory to serve resumes without reading the event log
     * @param queueCapacity events a watch may fall behind before it is closed as a slow consumer
     * @param heartbeat how long a stream stays silent before a bookmark or heartbeat is written
     * @param timeout longest life of a stream, and its default; the client then reconnects from its last revision
     */
    public record Watch(
            @DefaultValue("10000") int ringCapacity,
            @DefaultValue("1024") int queueCapacity,
            @DefaultValue("15s") Duration heartbeat,
            @DefaultValue("1h") Duration timeout) {

        public Watch {
            if (ringCapacity < 1 || queueCapacity < 1) {
                throw new IllegalArgumentException("taskplan.watch capacities must be positive");
            }
            if (!heartbeat.isPositive() || !timeout.isPositive()) {
                throw new IllegalArgumentException("taskplan.watch durations must be positive");
            }
        }
    }
}
