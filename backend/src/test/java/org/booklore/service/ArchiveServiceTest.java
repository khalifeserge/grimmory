package org.booklore.service;

import org.booklore.exception.APIException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ArchiveServiceTest {

    private final ArchiveService archiveService = new ArchiveService();

    @Test
    void testForEachEntryPrefix_ReadsExactBoundedPrefixes(@TempDir Path tempDir) throws IOException {
        Path cbz = tempDir.resolve("sample.cbz");
        byte[] largeData = new byte[1024];
        for (int i = 0; i < largeData.length; i++) {
            largeData[i] = (byte) (i & 0xFF);
        }
        byte[] smallData = new byte[]{10, 20, 30, 40};

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(cbz))) {
            zos.putNextEntry(new ZipEntry("001.jpg"));
            zos.write(largeData);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("002.jpg"));
            zos.write(smallData);
            zos.closeEntry();
        }

        Map<String, byte[]> extracted = new LinkedHashMap<>();
        archiveService.forEachEntryPrefix(cbz, List.of("001.jpg", "002.jpg", "missing.jpg"), 64, extracted::put);

        assertEquals(2, extracted.size());
        assertEquals(64, extracted.get("001.jpg").length);
        for (int i = 0; i < 64; i++) {
            assertEquals((byte) i, extracted.get("001.jpg")[i]);
        }
        assertArrayEquals(smallData, extracted.get("002.jpg"));
    }

    @Test
    void testGetEntryBytesPrefix_SingleEntryAndValidation(@TempDir Path tempDir) throws IOException {
        Path cbz = tempDir.resolve("single.cbz");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(cbz))) {
            zos.putNextEntry(new ZipEntry("page1.png"));
            zos.write(new byte[]{1, 2, 3, 4, 5, 6});
            zos.closeEntry();
        }

        assertArrayEquals(new byte[]{1, 2, 3}, archiveService.getEntryBytesPrefix(cbz, "page1.png", 3));
        assertThrows(IOException.class, () -> archiveService.getEntryBytesPrefix(cbz, "missing.png", 3));
        assertThrows(APIException.class, () -> archiveService.forEachEntryPrefix(cbz, List.of("page1.png"), -1, (_, _) -> {}));
    }
}
