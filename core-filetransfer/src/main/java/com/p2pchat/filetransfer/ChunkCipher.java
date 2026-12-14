package com.p2pchat.filetransfer;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Objects;

/**
 * Per-chunk AES-256-GCM encryption, per docs/architecture-spec.md §12 step 2 and §8. A fresh
 * random 12-byte nonce is generated for every chunk (a nonce must never repeat under the same
 * key, which is why it's generated per call rather than derived from, say, chunk index alone —
 * a bug in a deterministic derivation would be a silent, catastrophic GCM failure, whereas a
 * random nonce is safe as long as {@link SecureRandom} is doing its job). The nonce is carried
 * alongside the ciphertext in {@link EncryptedChunk}, matching {@code FileChunkPayload}'s
 * explicit {@code nonce} field in the spec's own .proto sketch.
 *
 * <p>F-13g: every encrypted chunk binds its context via AES-GCM Additional Authenticated Data
 * ({@link #aad(String, String, int, int)}: domain separator, {@code transferId}, {@code fileHash},
 * {@code chunkIndex}, and {@code chunkSize}) so chunks cannot be transplanted across transfers,
 * files, chunk indices, or chunk-size boundaries even under key reuse.
 *
 * <p>Verified by actually running this against real data (see the M4a section of README.md) —
 * including deliberate tamper and AAD-mismatch tests proving GCM's authentication catches
 * corruption and cross-context splicing rather than assuming it does.
 */
public final class ChunkCipher {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int NONCE_LENGTH_BYTES = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final byte[] AAD_DOMAIN = "p2p-chat/file-chunk-aad/v1".getBytes(StandardCharsets.UTF_8);

    private ChunkCipher() {
    }

    /**
     * Builds canonical length-prefixed AES-GCM AAD binding a chunk to its transfer metadata
     * (F-13g). Length-prefixing eliminates delimiter-ambiguity across arbitrary string values.
     */
    public static byte[] aad(String transferId, String fileHash, int chunkIndex, int chunkSize) {
        if (transferId == null || transferId.isEmpty()) {
            throw new IllegalArgumentException("transferId must not be null or empty");
        }
        if (fileHash == null || fileHash.isEmpty()) {
            throw new IllegalArgumentException("fileHash must not be null or empty");
        }
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive: " + chunkSize);
        }
        byte[] transferBytes = transferId.getBytes(StandardCharsets.UTF_8);
        byte[] hashBytes = fileHash.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(
                4 + AAD_DOMAIN.length
                        + 4 + transferBytes.length
                        + 4 + hashBytes.length
                        + 4
                        + 4);
        buf.putInt(AAD_DOMAIN.length);
        buf.put(AAD_DOMAIN);
        buf.putInt(transferBytes.length);
        buf.put(transferBytes);
        buf.putInt(hashBytes.length);
        buf.put(hashBytes);
        buf.putInt(chunkIndex);
        buf.putInt(chunkSize);
        return buf.array();
    }

    public static EncryptedChunk encrypt(FileKey key, int chunkIndex, byte[] plaintextChunk, byte[] aad) {
        requireValidAad(aad);
        try {
            byte[] nonce = new byte[NONCE_LENGTH_BYTES];
            new SecureRandom().nextBytes(nonce);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key.bytes(), "AES"),
                    new GCMParameterSpec(GCM_TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] ciphertext = cipher.doFinal(plaintextChunk);

            return new EncryptedChunk(chunkIndex, nonce, ciphertext);
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("Failed to encrypt chunk " + chunkIndex, e);
        }
    }

    /** Throws (unchecked) if the ciphertext, nonce, or AAD has been corrupted or tampered with — GCM's authentication tag check fails closed. */
    public static byte[] decrypt(FileKey key, EncryptedChunk chunk, byte[] aad) {
        requireValidAad(aad);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key.bytes(), "AES"),
                    new GCMParameterSpec(GCM_TAG_LENGTH_BITS, chunk.nonce()));
            cipher.updateAAD(aad);
            return cipher.doFinal(chunk.ciphertext());
        } catch (AEADBadTagException e) {
            throw new RuntimeException("Chunk " + chunk.chunkIndex() + " failed authentication "
                    + "(wrong key, corrupted ciphertext, AAD mismatch, or tampering)", e);
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("Failed to decrypt chunk " + chunk.chunkIndex(), e);
        }
    }

    private static void requireValidAad(byte[] aad) {
        Objects.requireNonNull(aad, "aad must not be null");
        if (aad.length == 0) {
            throw new IllegalArgumentException("aad must not be empty");
        }
    }
}
