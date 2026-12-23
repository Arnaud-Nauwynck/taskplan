package org.taskplan.server.store.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;

/**
 * Which log segments may be deleted: those covered by a snapshot and outside every enabled retention window.
 *
 * @param retainRevisions keep the last N revisions; 0 disables this criterion
 * @param retainTime keep segments modified within this duration; null disables this criterion
 */
record LogRetention(long retainRevisions, Duration retainTime, Clock clock) {

    /**
     * The segments to delete, oldest first. They form a prefix: the first segment to keep ends the list.
     *
     * @param stamps end revision of each segment
     * @param coverSegment segments before it are covered by the fallback snapshot
     * @param currentSegment the segment being appended to
     */
    List<Integer> victims(
            TreeMap<Integer, Long> stamps,
            int coverSegment,
            int currentSegment,
            long revision,
            IntFunction<Path> path) {
        List<Integer> victims = new ArrayList<>();
        for (Map.Entry<Integer, Long> stamp : stamps.entrySet()) {
            int number = stamp.getKey();
            if (number >= coverSegment
                    || number >= currentSegment
                    || !outside(path.apply(number), stamp.getValue(), revision)) {
                break;
            }
            victims.add(number);
        }
        return victims;
    }

    /** True when the segment is outside every enabled criterion; with none enabled it never is. */
    private boolean outside(Path segment, long stampRevision, long currentRevision) {
        boolean enabled = false;
        boolean outside = true;
        if (retainRevisions > 0) {
            enabled = true;
            outside &= stampRevision <= currentRevision - retainRevisions;
        }
        if (retainTime != null) {
            enabled = true;
            try {
                FileTime modified = Files.getLastModifiedTime(segment);
                outside &= modified.toInstant().isBefore(clock.instant().minus(retainTime));
            } catch (IOException e) {
                return false; // unknown age: keep it
            }
        }
        return enabled && outside;
    }
}
