package com.p2pchat.model.security;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;

/**
 * Manages a data directory's 256-bit vault master key ({@code <dataDir>/vault.master}).
 *
 * <p>Two storage modes are supported:
 * <ul>
 *   <li><b>Transparent local mode (default):</b> {@code vault.master} holds the 32-byte random
 *       master key framed with {@link KeyVaultCipher#MODE_UNLOCKED_RAW} and protected by OS
 *       owner-only file permissions (POSIX {@code 0600} / Windows NTFS owner-only DACL). All
 *       identity keys ({@code identity.key}, {@code signal-identity.key}) are encrypted under this
 *       master key with AES-256-GCM without requiring manual unlock on fresh/headless starts.
 *   <li><b>Passphrase-locked mode (opt-in):</b> {@code vault.master} wraps the same 32-byte master
 *       key under {@link KeyVaultCipher#MODE_PASSPHRASE} (PBKDF2-HMAC-SHA256 + AES-256-GCM).
 *       Because key files are encrypted under the master key rather than directly under the
 *       passphrase, enabling, rotating, or removing a passphrase re-wraps {@code vault.master}
 *       atomically in a single file rename without risking partial re-encryption across key files.
 * </ul>
 */
public final class VaultKeyManager {

    public static final String MASTER_KEY_FILE = "vault.master";
    public static final String MASTER_KEY_PURPOSE = "vault.master";
    public static final int MIN_PASSPHRASE_LENGTH = 8;

    private static final int UNLOCKED_RAW_WIRE_LENGTH = 6 + KeyVaultCipher.MASTER_KEY_BYTES;

    private VaultKeyManager() {
    }

    /** Returns {@code true} if {@code <dataDir>/vault.master} exists and is passphrase-protected. */
    public static boolean isPassphraseProtected(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir");
        Path file = dataDir.resolve(MASTER_KEY_FILE);
        if (!Files.exists(file)) {
            return false;
        }
        try {
            byte[] wire = Files.readAllBytes(file);
            return KeyVaultCipher.inspectMode(wire) == KeyVaultCipher.MODE_PASSPHRASE;
        } catch (IOException e) {
            throw new RuntimeException("Failed to inspect vault master key in " + dataDir, e);
        }
    }

    /**
     * Loads the 32-byte master key in transparent unlocked mode, creating a fresh random master
     * key if {@code vault.master} does not exist yet.
     *
     * @throws VaultLockedException if {@code vault.master} is passphrase-protected
     */
    public static byte[] loadOrCreateUnlockedMasterKey(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir");
        Path file = dataDir.resolve(MASTER_KEY_FILE);
        try {
            if (Files.exists(file)) {
                byte[] wire = Files.readAllBytes(file);
                byte mode = KeyVaultCipher.inspectMode(wire);
                if (mode == KeyVaultCipher.MODE_PASSPHRASE) {
                    throw new VaultLockedException(
                            "Vault in " + dataDir + " is passphrase-locked; unlock with passphrase first");
                }
                if (mode != KeyVaultCipher.MODE_UNLOCKED_RAW || wire.length != UNLOCKED_RAW_WIRE_LENGTH) {
                    throw new IllegalStateException("Malformed unlocked vault.master in " + dataDir);
                }
                return Arrays.copyOfRange(wire, 6, UNLOCKED_RAW_WIRE_LENGTH);
            }

            byte[] masterKey = KeyVaultCipher.randomBytes(KeyVaultCipher.MASTER_KEY_BYTES);
            writeUnlockedMasterKey(file, masterKey);
            return masterKey;
        } catch (VaultLockedException e) {
            throw e;
        } catch (IOException e) {
            throw new RuntimeException("Failed to load or create vault master key in " + dataDir, e);
        }
    }

    /**
     * Unlocks a passphrase-protected {@code vault.master} and returns the 32-byte master key.
     * If the vault is currently in transparent unlocked mode, returns the unlocked master key.
     *
     * @throws VaultLockedException if the passphrase is missing or wrong
     */
    public static byte[] unlockWithPassphrase(Path dataDir, char[] passphrase) {
        Objects.requireNonNull(dataDir, "dataDir");
        Path file = dataDir.resolve(MASTER_KEY_FILE);
        if (!Files.exists(file)) {
            return loadOrCreateUnlockedMasterKey(dataDir);
        }
        try {
            byte[] wire = Files.readAllBytes(file);
            byte mode = KeyVaultCipher.inspectMode(wire);
            if (mode == KeyVaultCipher.MODE_UNLOCKED_RAW) {
                if (wire.length != UNLOCKED_RAW_WIRE_LENGTH) {
                    throw new IllegalStateException("Malformed unlocked vault.master in " + dataDir);
                }
                return Arrays.copyOfRange(wire, 6, UNLOCKED_RAW_WIRE_LENGTH);
            }
            if (passphrase == null || passphrase.length == 0) {
                throw new VaultLockedException("Passphrase is required to unlock vault in " + dataDir);
            }
            byte[] masterKey = KeyVaultCipher.decryptWithPassphrase(wire, passphrase, MASTER_KEY_PURPOSE);
            if (masterKey.length != KeyVaultCipher.MASTER_KEY_BYTES) {
                throw new IllegalStateException("Decrypted vault.master has unexpected key length: " + masterKey.length);
            }
            return masterKey;
        } catch (VaultLockedException e) {
            throw e;
        } catch (IOException e) {
            throw new RuntimeException("Failed to read vault master key in " + dataDir, e);
        }
    }

    /**
     * Enables, changes, or clears passphrase protection on {@code <dataDir>/vault.master} by
     * re-wrapping {@code currentMasterKey}. Passing {@code null} or an empty {@code newPassphrase}
     * reverts to transparent OS-ACL-protected unlocked mode while keeping all key files encrypted.
     */
    public static void rewrapMasterKey(Path dataDir, byte[] currentMasterKey, char[] newPassphrase) {
        rewrapMasterKey(dataDir, currentMasterKey, newPassphrase, KeyVaultCipher.DEFAULT_PBKDF2_ITERATIONS);
    }

    /** Package/test overload allowing custom PBKDF2 iteration count (>= 10,000). */
    public static void rewrapMasterKey(
            Path dataDir,
            byte[] currentMasterKey,
            char[] newPassphrase,
            int pbkdf2Iterations) {
        Objects.requireNonNull(dataDir, "dataDir");
        if (currentMasterKey == null || currentMasterKey.length != KeyVaultCipher.MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("currentMasterKey must be 32 bytes");
        }
        Path file = dataDir.resolve(MASTER_KEY_FILE);
        try {
            if (newPassphrase == null || newPassphrase.length == 0) {
                writeUnlockedMasterKey(file, currentMasterKey);
                return;
            }
            if (newPassphrase.length < MIN_PASSPHRASE_LENGTH) {
                throw new IllegalArgumentException(
                        "Vault passphrase must be at least " + MIN_PASSPHRASE_LENGTH + " characters");
            }
            byte[] wrapped = KeyVaultCipher.encryptWithPassphrase(
                    currentMasterKey, newPassphrase, MASTER_KEY_PURPOSE, pbkdf2Iterations);
            SecureFileIO.writeOwnerOnly(file, wrapped);
        } catch (IOException e) {
            throw new RuntimeException("Failed to re-wrap vault master key in " + dataDir, e);
        }
    }

    private static void writeUnlockedMasterKey(Path file, byte[] masterKey) throws IOException {
        ByteBuffer out = ByteBuffer.allocate(UNLOCKED_RAW_WIRE_LENGTH);
        out.put(KeyVaultCipher.MAGIC);
        out.put(KeyVaultCipher.FORMAT_VERSION_V1);
        out.put(KeyVaultCipher.MODE_UNLOCKED_RAW);
        out.put(masterKey);
        SecureFileIO.writeOwnerOnly(file, out.array());
    }
}
