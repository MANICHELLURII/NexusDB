package com.nexusdb.server;

import java.io.ByteArrayInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.*;

class UploadLimitTest {
    @Test
    void enforcesActualBytesWithoutContentLength() throws Exception {
        try (var input = new UploadLimit(new ByteArrayInputStream(new byte[]{1, 2, 3}), 2)) {
            assertArrayEquals(new byte[]{1, 2}, input.readNBytes(2));
            assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, assertThrows(ApiFailure.class, input::read).status);
        }
        try (var input = new UploadLimit(new ByteArrayInputStream(new byte[]{1, 2}), 2)) {
            assertArrayEquals(new byte[]{1, 2}, input.readAllBytes());
        }
    }
}
