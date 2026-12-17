package org.booklore.service;

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.zip.ZipFile;
import com.github.junrar.Archive;
import com.github.junrar.exception.RarException;
import com.github.junrar.rarfile.FileHeader;
import lombok.extern.slf4j.Slf4j;
import org.booklore.exception.ApiError;
import org.booklore.util.ArchiveUtils;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

@Slf4j
@Service
public class ArchiveService {
    private static final int LOCK_STRIPE_COUNT = 256;
    private final ReentrantReadWriteLock[] lockStripes = IntStream.range(0, LOCK_STRIPE_COUNT)
            .mapToObj(_ -> new ReentrantReadWriteLock())
            .toArray(ReentrantReadWriteLock[]::new);

    private ReentrantReadWriteLock getFileLock(Path path) {
        int hash = path.toAbsolutePath().normalize().toString().hashCode();
        return lockStripes[Math.floorMod(hash, LOCK_STRIPE_COUNT)];
    }

    public record Entry(String name, long size) {}

    public List<Entry> getEntries(Path path) throws IOException {
        return streamEntries(path).toList();
    }

    private Stream<Entry> streamEntriesFromZip(Path path) throws IOException {
        try (ZipFile file = ZipFile.builder().setPath(path).get()) {
            // Collect to list then emit a stream so we collect all of the entries before
            // we close the zip file.
            return file.stream()
                    .filter(e -> !e.isDirectory())
                    .map(e -> new Entry(e.getName(), e.getSize()))
                    .collect(Collectors.toList())
                    .stream();
        }
    }

    private Stream<Entry> streamEntriesFromRar(Path path) throws IOException {
        try (var archive = new com.github.junrar.Archive(path.toFile())) {
            return archive.getFileHeaders()
                    .stream()
                    .filter(h -> !h.isDirectory())
                    .map(h -> new Entry(h.getFileName(), h.getFullUnpackSize()))
                    .toList()
                    .stream();
        } catch (RarException rarException) {
            throw new IOException(rarException);
        }
    }

    private Stream<Entry> streamEntriesFrom7z(Path path) throws IOException {
        try (var sevenZFile = new SevenZFile.Builder().setPath(path).get()) {
            return StreamSupport.stream(sevenZFile.getEntries().spliterator(), false)
                    .filter(e -> !e.isDirectory())
                    .map(entry -> new Entry(entry.getName(), entry.getSize()))
                    .toList()
                    .stream();
        }
    }

    public Stream<Entry> streamEntries(Path path) throws IOException {
        Lock lock = getFileLock(path).readLock();
        lock.lock();
        try {

            return switch(ArchiveUtils.detectArchiveType(path)) {
                case ZIP -> streamEntriesFromZip(path);
                case RAR -> streamEntriesFromRar(path);
                case SEVEN_ZIP -> streamEntriesFrom7z(path);
                case UNKNOWN -> throw new IOException("Unknown Archive Type");
            };
        } catch (IOException e) {
            throw new IOException("Failed to read archive", e);
        } finally {
            lock.unlock();
        }
    }

    public List<String> getEntryNames(Path path) throws IOException {
        return streamEntryNames(path).toList();
    }

    public Stream<String> streamEntryNames(Path path) throws IOException {
        return streamEntries(path).map(Entry::name);
    }

    private long transferZipEntryTo(Path path, String entryName, OutputStream outputStream) throws IOException {
        try (ZipFile zipFile = ZipFile.builder().setPath(path).get()) {
            var entry = zipFile.getEntry(entryName);

            if (entry == null || entry.isDirectory()) {
                throw new IOException("Entry not found in archive");
            }

            try (InputStream is = zipFile.getInputStream(entry)) {
                return is.transferTo(outputStream);
            }
        }
    }

    private long transferRarEntryTo(Path path, String entryName, OutputStream outputStream) throws IOException {
        try (var archive = new com.github.junrar.Archive(path.toFile())) {
            var fileHeader = archive.getFileHeaders()
                    .stream()
                    .filter(h -> !h.isDirectory())
                    .filter(h -> entryName.equals(h.getFileName()))
                    .findFirst()
                    .orElse(null);

            if (fileHeader == null) {
                throw new IOException("Entry not found in archive");
            }

            try (InputStream is = archive.getInputStream(fileHeader)) {
                return is.transferTo(outputStream);
            }
        } catch (RarException rarException) {
            throw new IOException(rarException);
        }
    }

    private long transfer7zEntryTo(Path path, String entryName, OutputStream outputStream) throws IOException {
        try (var sevenZFile = new SevenZFile.Builder().setPath(path).get()) {
            var entry = StreamSupport.stream(sevenZFile.getEntries().spliterator(), false)
                    .filter(e -> entryName.equals(e.getName()))
                    .filter(SevenZArchiveEntry::hasStream)
                    .findFirst()
                    .orElse(null);

            if (entry == null) {
                throw new IOException("Entry not found in archive");
            }

            try (InputStream is = sevenZFile.getInputStream(entry)) {
                return is.transferTo(outputStream);
            }
        }
    }

    public long transferEntryTo(Path path, String entryName, OutputStream outputStream) throws IOException {
        Lock lock = getFileLock(path).readLock();
        lock.lock();
        try {

            return switch(ArchiveUtils.detectArchiveType(path)) {
                case ZIP -> transferZipEntryTo(path, entryName, outputStream);
                case RAR -> transferRarEntryTo(path, entryName, outputStream);
                case SEVEN_ZIP -> transfer7zEntryTo(path, entryName, outputStream);
                case UNKNOWN -> throw new IOException("Unknown Archive Type");
            };
        } catch (Exception e) {
            throw new IOException("Failed to extract from archive: " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    public byte[] getEntryBytes(Path path, String entryName) throws IOException {
        try (
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        ) {
            transferEntryTo(path, entryName, outputStream);

            return outputStream.toByteArray();
        }
    }

    /**
     * Reads at most {@code maxBytes} from the given archive entry.
     * This is used to read image headers for dimension detection without
     * loading the full (potentially multi-MB) image into memory.
     *
     * @return a byte array of at most {@code maxBytes} containing the
     *         leading bytes of the entry
     */
    public byte[] getEntryBytesPrefix(Path path, String entryName, int maxBytes) throws IOException {
        if (maxBytes < 0) {
            throw ApiError.INVALID_INPUT.createException("maxBytes must be non-negative");
        }
        final byte[][] result = new byte[1][];
        forEachEntryPrefix(path, List.of(entryName), maxBytes, (_, bytes) -> result[0] = bytes);
        if (result[0] == null) {
            throw new IOException("Failed to extract from archive: Entry not found in archive");
        }
        return result[0];
    }

    /**
     * Reads at most {@code maxBytes} for each requested entry in {@code entryNames},
     * opening the underlying archive once instead of once per entry.
     * Missing or directory entries are skipped cleanly.
     */
    public void forEachEntryPrefix(
            Path path,
            Collection<String> entryNames,
            int maxBytes,
            BiConsumer<String, byte[]> consumer
    ) throws IOException {
        if (maxBytes < 0) {
            throw ApiError.INVALID_INPUT.createException("maxBytes must be non-negative");
        }
        if (entryNames == null || entryNames.isEmpty()) {
            return;
        }
        Lock lock = getFileLock(path).readLock();
        lock.lock();
        try {
            switch (ArchiveUtils.detectArchiveType(path)) {
                case ZIP -> forEachZipEntryPrefix(path, entryNames, maxBytes, consumer);
                case RAR -> forEachRarEntryPrefix(path, entryNames, maxBytes, consumer);
                case SEVEN_ZIP -> forEach7zEntryPrefix(path, entryNames, maxBytes, consumer);
                case UNKNOWN -> throw new IOException("Unknown Archive Type");
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to extract from archive: " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    private void forEachZipEntryPrefix(
            Path path,
            Collection<String> entryNames,
            int maxBytes,
            BiConsumer<String, byte[]> consumer
    ) throws IOException {
        try (ZipFile zipFile = ZipFile.builder().setPath(path).get()) {
            for (String entryName : entryNames) {
                var entry = zipFile.getEntry(entryName);
                if (entry == null || entry.isDirectory()) {
                    continue;
                }
                try (InputStream is = zipFile.getInputStream(entry)) {
                    consumer.accept(entryName, is.readNBytes(maxBytes));
                }
            }
        }
    }

    private void forEachRarEntryPrefix(
            Path path,
            Collection<String> entryNames,
            int maxBytes,
            BiConsumer<String, byte[]> consumer
    ) throws IOException {
        try (var archive = new Archive(path.toFile())) {
            List<FileHeader> allHeaders = archive.getFileHeaders();
            boolean mainSolid = archive.getMainHeader() != null && archive.getMainHeader().isSolid();
            boolean anyHeaderSolid = false;
            Map<String, FileHeader> headersByName = new HashMap<>(allHeaders.size() * 2);
            for (FileHeader fh : allHeaders) {
                if (!fh.isDirectory()) {
                    headersByName.putIfAbsent(fh.getFileName(), fh);
                    if (fh.isSolid()) {
                        anyHeaderSolid = true;
                    }
                }
            }

            if (mainSolid || anyHeaderSolid) {
                // Solid RAR archives share an LZSS dictionary across entries, so each entry
                // must be extracted sequentially in archive order without aborting mid-stream.
                Set<String> targets = new HashSet<>(entryNames);
                for (FileHeader fh : allHeaders) {
                    if (fh.isDirectory()) {
                        continue;
                    }
                    String name = fh.getFileName();
                    boolean wanted = targets.remove(name);
                    if (wanted) {
                        var sink = new BoundedDiscardOutputStream(maxBytes);
                        try {
                            archive.extractFile(fh, sink);
                        } catch (RarException rarEx) {
                            throw new IOException(rarEx);
                        }
                        consumer.accept(name, sink.toByteArray());
                        if (targets.isEmpty()) {
                            break;
                        }
                    } else {
                        try {
                            archive.extractFile(fh, OutputStream.nullOutputStream());
                        } catch (RarException rarEx) {
                            throw new IOException(rarEx);
                        }
                    }
                }
                return;
            }

            for (String entryName : entryNames) {
                FileHeader fh = headersByName.get(entryName);
                if (fh == null) {
                    continue;
                }
                var bounded = new BoundedOutputStream(maxBytes);
                try {
                    archive.extractFile(fh, bounded);
                } catch (RarException e) {
                    if (!isLimitReached(e)) {
                        throw new IOException(e);
                    }
                }
                consumer.accept(entryName, bounded.toByteArray());
            }
        } catch (RarException rarException) {
            throw new IOException(rarException);
        }
    }

    private void forEach7zEntryPrefix(
            Path path,
            Collection<String> entryNames,
            int maxBytes,
            BiConsumer<String, byte[]> consumer
    ) throws IOException {
        Set<String> remaining = new HashSet<>(entryNames);
        try (var sevenZFile = new SevenZFile.Builder().setPath(path).get()) {
            SevenZArchiveEntry entry;
            while (!remaining.isEmpty() && (entry = sevenZFile.getNextEntry()) != null) {
                if (entry.isDirectory() || !entry.hasStream()) {
                    continue;
                }
                String name = entry.getName();
                if (remaining.remove(name)) {
                    byte[] buf = new byte[maxBytes];
                    int total = 0;
                    while (total < maxBytes) {
                        int n = sevenZFile.read(buf, total, maxBytes - total);
                        if (n < 0) {
                            break;
                        }
                        total += n;
                    }
                    consumer.accept(name, total == maxBytes ? buf : Arrays.copyOf(buf, total));
                }
            }
        }
    }

    private static boolean isLimitReached(Throwable t) {
        while (t != null) {
            if (t instanceof BoundedOutputStream.LimitReachedException) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * OutputStream that retains only the leading {@code limit} bytes and discards the rest
     * without throwing, preserving stream state for solid archives.
     */
    static final class BoundedDiscardOutputStream extends OutputStream {
        private final byte[] buf;
        private int count;

        BoundedDiscardOutputStream(int limit) {
            this.buf = new byte[limit];
        }

        @Override
        public void write(int b) {
            if (count < buf.length) {
                buf[count++] = (byte) b;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) {
            int remaining = buf.length - count;
            if (remaining > 0) {
                int toCopy = Math.min(len, remaining);
                System.arraycopy(b, off, buf, count, toCopy);
                count += toCopy;
            }
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buf, count);
        }
    }

    /**
     * OutputStream that captures at most {@code limit} bytes, then throws
     * {@link LimitReachedException} to short-circuit the transfer.
     */
    static final class BoundedOutputStream extends OutputStream {
        private final byte[] buf;
        private int count;

        BoundedOutputStream(int limit) {
            this.buf = new byte[limit];
        }

        @Override
        public void write(int b) throws IOException {
            if (count >= buf.length) throw new LimitReachedException();
            buf[count++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int remaining = buf.length - count;
            if (remaining <= 0) throw new LimitReachedException();
            int toCopy = Math.min(len, remaining);
            System.arraycopy(b, off, buf, count, toCopy);
            count += toCopy;
            if (toCopy < len) throw new LimitReachedException();
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buf, count);
        }

        static final class LimitReachedException extends IOException {
            LimitReachedException() { super("Bounded output limit reached"); }

            @Override
            public synchronized Throwable fillInStackTrace() {
                return this;
            }
        }
    }

    public void extractEntryToPath(Path path, String entryName, Path outputPath) throws IOException {
        Lock lock = getFileLock(path).writeLock();
        lock.lock();

        boolean hasCreatedFile = false;
        try (OutputStream outputStream = Files.newOutputStream(outputPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            hasCreatedFile = true;

            transferEntryTo(path, entryName, outputStream);
        } catch (Exception e) {
            if (hasCreatedFile) {
                try {
                    Files.deleteIfExists(outputPath);
                } catch (Exception ce) {
                    e.addSuppressed(ce);
                }
            }

            throw new IOException("Failed to extract from archive: " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    public List<Path> extractToDirectory(Path path, Path outputPath) throws IOException {
        return extractToDirectory(path, outputPath, null);
    }

    public List<Path> extractToDirectory(Path path, Path outputPath, Predicate<Entry> predicate) throws IOException {
        List<Path> extractedPaths = new ArrayList<>();

        for (var entry : getEntries(path)) {
            if (predicate != null && !predicate.test(entry)) {
                continue;
            }

            Path entryPath = outputPath.resolve(entry.name).normalize();
            if (!entryPath.startsWith(outputPath)) {
                log.warn("Archive entry outside target directory: {}", entry.name);
                throw new IOException("Archive entry outside target directory");
            }

            if (Files.exists(entryPath)) {
                log.warn("Entry already exists, skipping: {}", entry.name);
                continue;
            }

            Files.createDirectories(entryPath.getParent());
            extractEntryToPath(path, entry.name, entryPath);

            extractedPaths.add(entryPath);
        }

        return extractedPaths;
    }
}
