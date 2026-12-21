package com.p2pchat.model.security;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

/**
 * Authenticated AES-256-GCM at-rest envelope cipher for local secret material ({@code identity.key},
 * {@code signal-identity.key}, and passphrase-wrapped {@code vault.master}).
 *
 * <p><b>Envelope layout ({@code P2PV} v1):</b>
 * <ul>
 *   <li>Bytes 0..3: ASCII magic {@code "P2PV"} ({@code 0x50 0x32 0x50 0x56})
 *   <li>Byte 4: format version {@code 0x01}
 *   <li>Byte 5: mode ({@link #MODE_UNLOCKED_RAW} {@code 0x00}, {@link #MODE_MASTER_KEY} {@code 0x01},
 *       or {@link #MODE_PASSPHRASE} {@code 0x02})
 *   <li>For {@link #MODE_MASTER_KEY}: 12-byte GCM IV + ciphertext + 16-byte GCM tag
 *   <li>For {@link #MODE_PASSPHRASE}: 4-byte big-endian PBKDF2 iteration count + 16-byte salt +
 *       12-byte GCM IV + ciphertext + 16-byte GCM tag
 * </ul>
 *
 * <p>Both the binary header prefix and the logical file {@code purpose} are bound into GCM's
 * Additional Authenticated Data (AAD), preventing cross-file ciphertext swapping (e.g. replacing
 * {@code signal-identity.key} with {@code identity.key}) or header downgrade attacks.
 */
public final class KeyVaultCipher {

    public static final byte[] MAGIC = new byte[]{'P', '2', 'P', 'V'};
    public static final byte FORMAT_VERSION_V1 = 0x01;

    public static final byte MODE_UNLOCKED_RAW = 0x00;
    public static final byte MODE_MASTER_KEY = 0x01;
    public static final byte MODE_PASSPHRASE = 0x02;

    public static final int MASTER_KEY_BYTES = 32;
    public static final int GCM_IV_BYTES = 12;
    public static final int GCM_TAG_BITS = 128;
    public static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    public static final int PBKDF2_SALT_BYTES = 16;
    public static final int DEFAULT_PBKDF2_ITERATIONS = 600_000;
    public static final int MIN_PBKDF2_ITERATIONS = 10_000;

    private static final int HEADER_PREFIX_BYTES = 6;
    private static final SecureRandom RNG = new SecureRandom();

    private KeyVaultCipher() {
    }

    /**
     * Returns {@code true} when {@code wire} begins with the 4-byte {@code P2PV} envelope magic.
     * Legacy plaintext PKCS#8 Ed25519 keys begin with {@code 0x30} and legacy libsignal identity
     * protobufs begin with {@code 0x0A}, so detection is unambiguous.
     */
    public static boolean isEncryptedEnvelope(byte[] wire) {
        return wire != null
                && wire.length >= HEADER_PREFIX_BYTES
                && wire[0] == MAGIC[0]
                && wire[1] == MAGIC[1]
                && wire[2] == MAGIC[2]
                && wire[3] == MAGIC[3];
    }

    /** Returns the envelope mode byte after validating the {@code P2PV} v1 header. */
    public static byte inspectMode(byte[] wire) {
        validateHeaderPrefix(wire);
        return wire[5];
    }

    /** Encrypts {@code plaintext} under a 32-byte AES-256 {@code masterKey} bound to {@code purpose}. */
    public static byte[] encryptWithMasterKey(byte[] plaintext, byte[] masterKey, String purpose) {
        Objects.requireNonNull(plaintext, "plaintext");
        validateMasterKey(masterKey);
        validatePurpose(purpose);

        byte[] header = new byte[]{MAGIC[0], MAGIC[1], MAGIC[2], MAGIC[3], FORMAT_VERSION_V1, MODE_MASTER_KEY};
        byte[] iv = randomBytes(GCM_IV_BYTES);
        byte[] ciphertext = aesGcmEncrypt(masterKey, iv, buildAad(header, purpose), plaintext);

        ByteBuffer out = ByteBuffer.allocate(header.length + iv.length + ciphertext.length);
        out.put(header);
        out.put(iv);
        out.put(ciphertext);
        return out.array();
    }

    /** Decrypts a {@link #MODE_MASTER_KEY} envelope using {@code masterKey} and {@code purpose}. */
    public static byte[] decryptWithMasterKey(byte[] wire, byte[] masterKey, String purpose) {
        validateHeaderPrefix(wire);
        validateMasterKey(masterKey);
        validatePurpose(purpose);

        if (wire[5] != MODE_MASTER_KEY) {
            throw new IllegalArgumentException("Expected MODE_MASTER_KEY (0x01), got mode 0x"
                    + String.format("%02x", wire[5]));
        }
        int minLen = HEADER_PREFIX_BYTES + GCM_IV_BYTES + GCM_TAG_BYTES;
        if (wire.length < minLen) {
            throw new IllegalArgumentException("Truncated P2PV master-key envelope (" + wire.length + " bytes)");
        }

        byte[] header = Arrays.copyOfRange(wire, 0, HEADER_PREFIX_BYTES);
        byte[] iv = Arrays.copyOfRange(wire, HEADER_PREFIX_BYTES, HEADER_PREFIX_BYTES + GCM_IV_BYTES);
        byte[] ciphertext = Arrays.copyOfRange(wire, HEADER_PREFIX_BYTES + GCM_IV_BYTES, wire.length);
        return aesGcmDecrypt(masterKey, iv, buildAad(header, purpose), ciphertext);
    }

    /** Encrypts {@code plaintext} under a user passphrase with {@link #DEFAULT_PBKDF2_ITERATIONS}. */
    public static byte[] encryptWithPassphrase(byte[] plaintext, char[] passphrase, String purpose) {
        return encryptWithPassphrase(plaintext, passphrase, purpose, DEFAULT_PBKDF2_ITERATIONS);
    }

    /** Encrypts {@code plaintext} under a user passphrase with an explicit PBKDF2 iteration count. */
    public static byte[] encryptWithPassphrase(
            byte[] plaintext,
            char[] passphrase,
            String purpose,
            int iterations) {
        Objects.requireNonNull(plaintext, "plaintext");
        validatePassphrase(passphrase);
        validatePurpose(purpose);
        if (iterations < MIN_PBKDF2_ITERATIONS) {
            throw new IllegalArgumentException("PBKDF2 iterations must be >= " + MIN_PBKDF2_ITERATIONS);
        }

        byte[] salt = randomBytes(PBKDF2_SALT_BYTES);
        byte[] iv = randomBytes(GCM_IV_BYTES);

        ByteBuffer headerBuf = ByteBuffer.allocate(HEADER_PREFIX_BYTES + 4 + PBKDF2_SALT_BYTES);
        headerBuf.put(MAGIC);
        headerBuf.put(FORMAT_VERSION_V1);
        headerBuf.put(MODE_PASSPHRASE);
        headerBuf.putInt(iterations);
        headerBuf.put(salt);
        byte[] header = headerBuf.array();

        byte[] derivedKey = deriveKey(passphrase, salt, iterations);
        try {
            byte[] ciphertext = aesGcmEncrypt(derivedKey, iv, buildAad(header, purpose), plaintext);
            ByteBuffer out = ByteBuffer.allocate(header.length + iv.length + ciphertext.length);
            out.put(header);
            out.put(iv);
            out.put(ciphertext);
            return out.array();
        } finally {
            Arrays.fill(derivedKey, (byte) 0);
        }
    }

    /** Decrypts a {@link #MODE_PASSPHRASE} envelope using {@code passphrase} and {@code purpose}. */
    public static byte[] decryptWithPassphrase(byte[] wire, char[] passphrase, String purpose) {
        validateHeaderPrefix(wire);
        validatePassphrase(passphrase);
        validatePurpose(purpose);

        if (wire[5] != MODE_PASSPHRASE) {
            throw new IllegalArgumentException("Expected MODE_PASSPHRASE (0x02), got mode 0x"
                    + String.format("%02x", wire[5]));
        }
        int headerLen = HEADER_PREFIX_BYTES + 4 + PBKDF2_SALT_BYTES;
        int minLen = headerLen + GCM_IV_BYTES + GCM_TAG_BYTES;
        if (wire.length < minLen) {
            throw new IllegalArgumentException("Truncated P2PV passphrase envelope (" + wire.length + " bytes)");
        }

        ByteBuffer buf = ByteBuffer.wrap(wire);
        buf.position(HEADER_PREFIX_BYTES);
        int iterations = buf.getInt();
        if (iterations < MIN_PBKDF2_ITERATIONS || iterations > 10_000_000) {
            throw new IllegalArgumentException("Out-of-range PBKDF2 iteration count in vault header: " + iterations);
        }
        byte[] salt = new byte[PBKDF2_SALT_BYTES];
        buf.get(salt);
        byte[] iv = new byte[GCM_IV_BYTES];
        buf.get(iv);
        byte[] ciphertext = new byte[buf.remaining()];
        buf.get(ciphertext);

        byte[] header = Arrays.copyOfRange(wire, 0, headerLen);
        byte[] derivedKey = deriveKey(passphrase, salt, iterations);
        try {
            return aesGcmDecrypt(derivedKey, iv, buildAad(header, purpose), ciphertext);
        } finally {
            Arrays.fill(derivedKey, (byte) 0);
        }
    }

    private static void validateHeaderPrefix(byte[] wire) {
        if (!isEncryptedEnvelope(wire)) {
            throw new IllegalArgumentException("Data is not a P2PV encrypted key-vault envelope");
        }
        if (wire[4] != FORMAT_VERSION_V1) {
            throw new IllegalArgumentException("Unsupported P2PV envelope version: " + wire[4]);
        }
    }

    private static void validateMasterKey(byte[] masterKey) {
        if (masterKey == null || masterKey.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("Vault master key must be exactly " + MASTER_KEY_BYTES + " bytes");
        }
    }

    private static void validatePassphrase(char[] passphrase) {
        if (passphrase == null || passphrase.length == 0) {
            throw new IllegalArgumentException("Passphrase must not be empty");
        }
    }

    private static void validatePurpose(String purpose) {
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("Vault purpose must not be blank");
        }
    }

    private static byte[] buildAad(byte[] header, String purpose) {
        byte[] purposeBytes = ("p2pchat-vault-v1:" + purpose).getBytes(StandardCharsets.UTF_8);
        ByteBuffer aad = ByteBuffer.allocate(header.length + 1 + purposeBytes.length);
        aad.put(header);
        aad.put((byte) 0x00);
        aad.put(purposeBytes);
        return aad.array();
    }

    private static byte[] deriveKey(char[] passphrase, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(passphrase, salt, iterations, MASTER_KEY_BYTES * 8);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", e);
        } finally {
            spec.clearPassword();
        }
    }

    private static byte[] aesGcmEncrypt(byte[] key, byte[] iv, byte[] aad, byte[] plaintext) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad);
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM encryption failed", e);
        }
    }

    private static byte[] aesGcmDecrypt(byte[] key, byte[] iv, byte[] aad, byte[] ciphertext) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad);
            return cipher.doFinal(ciphertext);
        } catch (AEADBadTagException e) {
            throw new VaultLockedException("Key vault authentication failed (wrong passphrase or tampered key file)", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM decryption failed", e);
        }
    }

    static byte[] randomBytes(int length) {
        byte[] out = new byte[length];
        RNG.nextBytes(out);
        return out;
    }
}
