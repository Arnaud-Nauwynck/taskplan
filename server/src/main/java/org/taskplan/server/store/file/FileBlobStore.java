package org.taskplan.server.store.file;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.PayloadTooLargeException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.BlobStore;

/**
 * Blobs as files of one directory, {@code <data-dir>/artifacts/}: the content in {@code <ref>}, the owning plan in {@code
 * <ref>.plan}, and an empty {@code <ref>.sealed} once an artifact names it.
 */
public final class FileBlobStore implements BlobStore {

    private static final Pattern REF = Pattern.compile("blob-[0-9a-f]{32}");
    private static final String PLAN_SUFFIX = ".plan";
    private static final String SEALED_SUFFIX = ".sealed";

    private final Path directory;
    private final long maxSize;

    public FileBlobStore(Path directory, long maxSize) {
        this.directory = directory;
        this.maxSize = maxSize;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public synchronized String create(String plan, byte[] content) {
        checkSize(content.length);
        String ref = "blob-" + UUID.randomUUID().toString().replace("-", "");
        try {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(ref + PLAN_SUFFIX), plan, StandardCharsets.UTF_8);
            Files.write(directory.resolve(ref), content, StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return ref;
    }

    @Override
    public synchronized long append(String ref, String plan, long offset, byte[] content) {
        Path file = find(ref, plan)
                .orElseThrow(() -> new NotFoundException("no upload '" + ref + "' in plan " + plan, ref));
        if (Files.exists(directory.resolve(ref + SEALED_SUFFIX))) {
            throw new VersionConflictException("upload '" + ref + "' is already used by an artifact", ref);
        }
        try {
            long size = Files.size(file);
            if (offset != size) {
                throw new VersionConflictException("upload '" + ref + "' has " + size + " bytes, not " + offset, ref);
            }
            checkSize(size + content.length);
            Files.write(file, content, StandardOpenOption.APPEND);
            return size + content.length;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized Optional<Sealed> seal(String ref, String plan) {
        Optional<Path> found = find(ref, plan);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Path file = found.get();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long size = 0;
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                    digest.update(buffer, 0, n);
                    size += n;
                }
            }
            Files.write(directory.resolve(ref + SEALED_SUFFIX), new byte[0]);
            // the artifact's log record must not outlive its content in a crash
            sync(file);
            sync(directory.resolve(ref + PLAN_SUFFIX));
            sync(directory);
            Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
            return Optional.of(new Sealed(size, HexFormat.of().formatHex(digest.digest())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sync(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    @Override
    public InputStream open(String ref) throws IOException {
        if (!REF.matcher(ref).matches()) {
            throw new NoSuchFileException(ref);
        }
        return Files.newInputStream(directory.resolve(ref));
    }

    @Override
    public synchronized void delete(String ref) {
        if (!REF.matcher(ref).matches()) {
            return;
        }
        try {
            Files.deleteIfExists(directory.resolve(ref));
            Files.deleteIfExists(directory.resolve(ref + PLAN_SUFFIX));
            Files.deleteIfExists(directory.resolve(ref + SEALED_SUFFIX));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public List<String> modifiedBefore(Instant time) {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(file -> REF.matcher(name(file)).matches())
                    .filter(file -> file.toFile().lastModified() < time.toEpochMilli())
                    .map(FileBlobStore::name)
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String name(Path file) {
        return String.valueOf(file.getFileName());
    }

    private Optional<Path> find(String ref, String plan) {
        if (!REF.matcher(ref).matches()) {
            return Optional.empty();
        }
        Path file = directory.resolve(ref);
        try {
            String owner = Files.readString(directory.resolve(ref + PLAN_SUFFIX), StandardCharsets.UTF_8);
            return owner.equals(plan) && Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void checkSize(long size) {
        if (size > maxSize) {
            throw new PayloadTooLargeException("artifact content of " + size + " bytes is over " + maxSize);
        }
    }
}
