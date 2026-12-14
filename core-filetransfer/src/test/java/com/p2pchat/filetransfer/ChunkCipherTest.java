package com.p2pchat.filetransfer;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChunkCipherTest {

    private static byte[] sampleAad(int chunkIndex) {
        return ChunkCipher.aad("transfer-1", "a".repeat(64), chunkIndex, 262_144);
    }

    @Test
    void encryptDecryptRoundTrip() {
        FileKey key = FileKey.generate();
        byte[] originalData = "Super secret chunk data to encrypt".getBytes();
        byte[] aad = sampleAad(0);

        EncryptedChunk encrypted = ChunkCipher.encrypt(key, 0, originalData, aad);
        assertThat(encrypted.chunkIndex()).isEqualTo(0);
        assertThat(encrypted.nonce()).hasSize(12);
        assertThat(encrypted.ciphertext().length).isGreaterThan(originalData.length);

        byte[] decrypted = ChunkCipher.decrypt(key, encrypted, aad);
        assertThat(decrypted).isEqualTo(originalData);
    }

    @Test
    void rejectTamperedCiphertext() {
        FileKey key = FileKey.generate();
        byte[] originalData = "Sensitive data".getBytes();
        byte[] aad = sampleAad(0);

        EncryptedChunk encrypted = ChunkCipher.encrypt(key, 0, originalData, aad);
        byte[] tamperedCiphertext = encrypted.ciphertext().clone();
        tamperedCiphertext[0] ^= 0x01; // flip 1 bit

        EncryptedChunk tamperedChunk = new EncryptedChunk(0, encrypted.nonce(), tamperedCiphertext);

        assertThatThrownBy(() -> ChunkCipher.decrypt(key, tamperedChunk, aad))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("failed authentication");
    }

    @Test
    void rejectWrongKey() {
        FileKey key1 = FileKey.generate();
        FileKey key2 = FileKey.generate();
        byte[] originalData = "Test payload".getBytes();
        byte[] aad = sampleAad(0);

        EncryptedChunk encrypted = ChunkCipher.encrypt(key1, 0, originalData, aad);

        assertThatThrownBy(() -> ChunkCipher.decrypt(key2, encrypted, aad))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("failed authentication");
    }

    @Test
    void rejectAadMismatchesAcrossAllBoundFields() {
        FileKey key = FileKey.generate();
        byte[] originalData = "Context-bound payload".getBytes();
        byte[] expectedAad = ChunkCipher.aad("t-1", "f".repeat(64), 3, 1024);

        EncryptedChunk encrypted = ChunkCipher.encrypt(key, 3, originalData, expectedAad);

        assertThatThrownBy(() -> ChunkCipher.decrypt(key, encrypted, ChunkCipher.aad("t-2", "f".repeat(64), 3, 1024)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("failed authentication");
        assertThatThrownBy(() -> ChunkCipher.decrypt(key, encrypted, ChunkCipher.aad("t-1", "e".repeat(64), 3, 1024)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("failed authentication");
        assertThatThrownBy(() -> ChunkCipher.decrypt(key, encrypted, ChunkCipher.aad("t-1", "f".repeat(64), 4, 1024)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("failed authentication");
        assertThatThrownBy(() -> ChunkCipher.decrypt(key, encrypted, ChunkCipher.aad("t-1", "f".repeat(64), 3, 2048)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("failed authentication");
    }

    @Test
    void rejectNullOrEmptyAad() {
        FileKey key = FileKey.generate();
        byte[] data = "payload".getBytes();
        byte[] validAad = sampleAad(0);
        EncryptedChunk encrypted = ChunkCipher.encrypt(key, 0, data, validAad);

        assertThatThrownBy(() -> ChunkCipher.encrypt(key, 0, data, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ChunkCipher.encrypt(key, 0, data, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChunkCipher.decrypt(key, encrypted, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ChunkCipher.decrypt(key, encrypted, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
