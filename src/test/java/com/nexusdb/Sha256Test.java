package com.nexusdb;

import com.nexusdb.core.hashing.Sha256;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class Sha256Test {
    @ParameterizedTest
    @CsvSource({
            "'', e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "abc, ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq,"
                    + " 248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
    })
    void matchesKnownVectors(String input, String expected) throws Exception {
        byte[] bytes = input.getBytes(StandardCharsets.US_ASCII);
        assertEquals(expected, Sha256.hash(bytes));
        assertEquals(expected, Sha256.hash(new ByteArrayInputStream(bytes)));
    }
}
