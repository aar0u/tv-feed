package io.github.tvfeed;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;

final class AtomicFiles {
    private static final String TEMP_PREFIX = ".tvfeed-";
    private static final String TEMP_SUFFIX = ".tmp";
    private static final Pattern TEMP_NAME = Pattern.compile(Pattern.quote(TEMP_PREFIX) + ".*" + Pattern.quote(TEMP_SUFFIX));

    static boolean isTemporaryFile(Path path) {
        return TEMP_NAME.matcher(path.getFileName().toString()).matches();
    }

    static boolean sameFile(Path first, Path second) throws IOException {
        try {
            return Files.isSameFile(first, second);
        } catch (NoSuchFileException ignored) {
            return false;
        }
    }

    static void replace(Path path, byte[]... parts) throws IOException {
        Path temporary = Files.createTempFile(path.toAbsolutePath().getParent(), TEMP_PREFIX, TEMP_SUFFIX);
        try {
            try (OutputStream output = Files.newOutputStream(temporary)) {
                for (byte[] part : parts) output.write(part);
            }
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException error) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private AtomicFiles() {}
}
