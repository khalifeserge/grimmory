package org.booklore.service.reader;

import org.booklore.exception.ApiError;
import org.booklore.exception.APIException;
import org.booklore.model.dto.response.CbxPageDimension;
import org.booklore.model.entity.BookEntity;
import org.booklore.repository.BookRepository;
import org.booklore.service.ArchiveService;
import org.booklore.util.FileUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CbxReaderServiceTest {

    @Mock
    BookRepository bookRepository;

    @Mock
    ArchiveService archiveService;

    @InjectMocks
    CbxReaderService cbxReaderService;

    BookEntity bookEntity;
    Path cbzPath;

    @BeforeEach
    void setup() throws Exception {
        bookEntity = new BookEntity();
        bookEntity.setId(1L);
        cbzPath = Path.of("/tmp/test.cbz");
    }

    @Test
    void testGetAvailablePages_ThrowsOnMissingBook() {
        when(bookRepository.findByIdForStreaming(2L)).thenReturn(Optional.empty());
        assertThrows(ApiError.BOOK_NOT_FOUND.createException().getClass(), () -> cbxReaderService.getAvailablePages(2L));
    }

    @Test
    void testGetAvailablePages_Success() throws Exception {
        when(bookRepository.findByIdForStreaming(1L)).thenReturn(Optional.of(bookEntity));
        when(archiveService.streamEntryNames(cbzPath)).then((i) -> Stream.of("1.jpg"));

        try (
            MockedStatic<FileUtils> fileUtilsStatic = mockStatic(FileUtils.class);
            MockedStatic<Files> filesStatic = mockStatic(Files.class);
        ) {
            fileUtilsStatic.when(() -> FileUtils.getBookFullPath(bookEntity)).thenReturn(cbzPath);
            filesStatic.when(() -> Files.getLastModifiedTime(cbzPath)).thenReturn(FileTime.from(Instant.now()));

            List<Integer> pages = cbxReaderService.getAvailablePages(1L);
            assertEquals(List.of(1), pages);
        }
    }

    @Test
    void testStreamPageImage_Success() throws Exception {
        when(bookRepository.findByIdForStreaming(1L)).thenReturn(Optional.of(bookEntity));
        when(archiveService.streamEntryNames(cbzPath)).then((i) -> Stream.of("1.jpg"));
        when(
            archiveService.transferEntryTo(eq(cbzPath), eq("1.jpg"), any())
        ).then((i) -> {i.getArgument(2, OutputStream.class).write(new byte[]{1, 2, 3}); return null; });
        try (
            MockedStatic<FileUtils> fileUtilsStatic = mockStatic(FileUtils.class);
            MockedStatic<Files> filesStatic = mockStatic(Files.class);
        ) {
            fileUtilsStatic.when(() -> FileUtils.getBookFullPath(bookEntity)).thenReturn(cbzPath);
            filesStatic.when(() -> Files.getLastModifiedTime(cbzPath)).thenReturn(FileTime.from(Instant.now()));

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            cbxReaderService.streamPageImage(1L, 1, out);
            assertArrayEquals(new byte[]{1, 2, 3}, out.toByteArray());
        }
    }

    @Test
    void testStreamPageImage_PageOutOfRange_Throws() throws Exception {
        when(bookRepository.findByIdForStreaming(1L)).thenReturn(Optional.of(bookEntity));
        when(archiveService.streamEntryNames(cbzPath)).then((i) -> Stream.of("1.jpg"));
        try (
            MockedStatic<FileUtils> fileUtilsStatic = mockStatic(FileUtils.class);
            MockedStatic<Files> filesStatic = mockStatic(Files.class);
        ) {
            fileUtilsStatic.when(() -> FileUtils.getBookFullPath(bookEntity)).thenReturn(cbzPath);
            filesStatic.when(() -> Files.getLastModifiedTime(cbzPath)).thenReturn(FileTime.from(Instant.now()));

            assertThrows(
                    FileNotFoundException.class,
                    () -> cbxReaderService.streamPageImage(1L, 2, new ByteArrayOutputStream())
            );
        }
    }

    @Test
    void testStreamPageImage_EntryNotFound_Throws() throws Exception {
        when(bookRepository.findByIdForStreaming(1L)).thenReturn(Optional.of(bookEntity));
        when(archiveService.streamEntryNames(cbzPath)).then((i) -> Stream.of("1.jpg"));
        try (
            MockedStatic<FileUtils> fileUtilsStatic = mockStatic(FileUtils.class);
            MockedStatic<Files> filesStatic = mockStatic(Files.class);
        ) {
            fileUtilsStatic.when(() -> FileUtils.getBookFullPath(bookEntity)).thenReturn(cbzPath);
            filesStatic.when(() -> Files.getLastModifiedTime(cbzPath)).thenReturn(FileTime.from(Instant.now()));

            assertThrows(
                    FileNotFoundException.class,
                    () -> cbxReaderService.streamPageImage(1L, 2, new ByteArrayOutputStream())
            );
        }
    }

    @Test
    void testStreamPageImage_InvalidBookType_Throws() {
        when(bookRepository.findByIdForStreaming(1L)).thenReturn(Optional.of(bookEntity));
        APIException ex = assertThrows(APIException.class, () ->
                cbxReaderService.streamPageImage(1L, "../traversal", 1, new ByteArrayOutputStream())
        );
        assertTrue(ex.getMessage().contains("Invalid book type"), "Expected INVALID_INPUT, got: " + ex.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testGetPageDimensions_UsesSingleBatchScan() throws Exception {
        byte[] page1Png = createPngBytes(800, 1200);
        byte[] page2Png = createPngBytes(1600, 1000);
        byte[] corrupt = new byte[]{0, 1, 2, 3};

        when(bookRepository.findByIdForStreaming(1L)).thenReturn(Optional.of(bookEntity));
        when(archiveService.streamEntryNames(cbzPath)).then((_) -> Stream.of("003.jpg", "001.png", "002.png"));
        doAnswer(inv -> {
            BiConsumer<String, byte[]> consumer = inv.getArgument(3);
            consumer.accept("001.png", page1Png);
            consumer.accept("002.png", page2Png);
            consumer.accept("003.jpg", corrupt);
            return null;
        }).when(archiveService).forEachEntryPrefix(eq(cbzPath), eq(List.of("001.png", "002.png", "003.jpg")), anyInt(), any());

        try (
            MockedStatic<FileUtils> fileUtilsStatic = mockStatic(FileUtils.class);
            MockedStatic<Files> filesStatic = mockStatic(Files.class);
        ) {
            fileUtilsStatic.when(() -> FileUtils.getBookFullPath(bookEntity)).thenReturn(cbzPath);
            filesStatic.when(() -> Files.getLastModifiedTime(cbzPath)).thenReturn(FileTime.from(Instant.now()));

            List<CbxPageDimension> dims = cbxReaderService.getPageDimensions(1L, null);
            assertEquals(3, dims.size());

            assertEquals(1, dims.get(0).getPageNumber());
            assertEquals(800, dims.get(0).getWidth());
            assertEquals(1200, dims.get(0).getHeight());
            assertFalse(dims.get(0).isWide());

            assertEquals(2, dims.get(1).getPageNumber());
            assertEquals(1600, dims.get(1).getWidth());
            assertEquals(1000, dims.get(1).getHeight());
            assertTrue(dims.get(1).isWide());

            assertEquals(3, dims.get(2).getPageNumber());
            assertEquals(0, dims.get(2).getWidth());
            assertEquals(0, dims.get(2).getHeight());

            verify(archiveService, times(1)).forEachEntryPrefix(eq(cbzPath), any(), anyInt(), any());
            verify(archiveService, never()).getEntryBytesPrefix(any(), any(), anyInt());
        }
    }

    private static byte[] createPngBytes(int width, int height) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }
}
