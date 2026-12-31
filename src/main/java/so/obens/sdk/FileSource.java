package so.obens.sdk;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * A file to put in a farmer's file field: use it as the field's value (or inside a list of them for a multi-file field)
 * and the SDK uploads the bytes and writes the link. A link needs no wrapper: put the address (a string) as the value.
 */
public final class FileSource {
    private final String name;
    private final Path path;
    private final byte[] bytes;

    private FileSource(String name, Path path, byte[] bytes) {
        this.name = name;
        this.path = path;
        this.bytes = bytes;
    }

    /** A file on disk, read when it is uploaded. Its name is the file's. */
    public static FileSource of(Path path) {
        Objects.requireNonNull(path, "path");
        return new FileSource(path.getFileName().toString(), path, null);
    }

    /** Bytes you already have, with the name they are stored under. */
    public static FileSource of(String name, byte[] bytes) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("a file needs a name");
        return new FileSource(name, null, Objects.requireNonNull(bytes, "bytes"));
    }

    public String name() {
        return name;
    }

    byte[] bytes() {
        if (bytes != null) return bytes;
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + path, e);
        }
    }
}
