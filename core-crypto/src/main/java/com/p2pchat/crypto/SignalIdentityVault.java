package com.p2pchat.crypto;

import com.p2pchat.model.security.KeyVaultCipher;
import com.p2pchat.model.security.SecureFileIO;
import com.p2pchat.model.security.VaultKeyManager;
import com.p2pchat.model.security.VaultLockedException;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.util.KeyHelper;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Persists the Signal identity ({@link IdentityKeyPair} + registration ID) to disk using
 * {@link SecureFileIO} owner-only permissions (POSIX {@code 0600} + Windows NTFS owner-only DACL)
 * and {@link KeyVaultCipher} AES-256-GCM at-rest encryption under the data directory's vault
 * master key. Legacy unencrypted {@code signal-identity.key} files are read transparently and
 * automatically migrated to encrypted format on load.
 */
public final class SignalIdentityVault {

    private static final String SIGNAL_KEY_PURPOSE = "signal-identity.key";

    private SignalIdentityVault() {
    }

    public static SignalIdentity loadOrCreate(Path dataDir) {
        return loadOrCreate(dataDir, VaultKeyManager.loadOrCreateUnlockedMasterKey(dataDir));
    }

    public static SignalIdentity loadOrCreate(Path dataDir, byte[] vaultMasterKey) {
        try {
            Path keyFile = dataDir.resolve("signal-identity.key");
            Path regFile = dataDir.resolve("signal-identity.reg");

            boolean hasKey = Files.exists(keyFile);
            boolean hasReg = Files.exists(regFile);
            if (hasKey && hasReg) {
                byte[] onDisk = Files.readAllBytes(keyFile);
                byte[] serializedKeyPair = KeyVaultCipher.isEncryptedEnvelope(onDisk)
                        ? KeyVaultCipher.decryptWithMasterKey(onDisk, vaultMasterKey, SIGNAL_KEY_PURPOSE)
                        : onDisk;
                IdentityKeyPair keyPair;
                try {
                    keyPair = new IdentityKeyPair(serializedKeyPair);
                    if (!KeyVaultCipher.isEncryptedEnvelope(onDisk)) {
                        byte[] encrypted = KeyVaultCipher.encryptWithMasterKey(
                                serializedKeyPair, vaultMasterKey, SIGNAL_KEY_PURPOSE);
                        SecureFileIO.writeOwnerOnly(keyFile, encrypted);
                    }
                } finally {
                    Arrays.fill(serializedKeyPair, (byte) 0);
                }

                byte[] regBytes = Files.readAllBytes(regFile);
                if (regBytes.length != 4) {
                    throw new IllegalStateException(
                            "Corrupted signal-identity.reg (expected 4 bytes, got " + regBytes.length + ")");
                }
                int registrationId = ByteBuffer.wrap(regBytes).getInt();
                return new SignalIdentity(keyPair, registrationId);
            }
            if (hasKey) {
                throw new IllegalStateException(
                        "Partial Signal identity state in " + dataDir
                                + ": signal-identity.key exists without signal-identity.reg; refusing to overwrite key");
            }

            Files.createDirectories(dataDir);
            IdentityKeyPair keyPair = IdentityKeyPair.generate();
            int registrationId = KeyHelper.generateRegistrationId(false);

            byte[] serialized = keyPair.serialize();
            byte[] encryptedKey;
            try {
                encryptedKey = KeyVaultCipher.encryptWithMasterKey(serialized, vaultMasterKey, SIGNAL_KEY_PURPOSE);
            } finally {
                Arrays.fill(serialized, (byte) 0);
            }

            // Write .reg first and .key last via atomic sibling rename so an interrupted first run
            // never leaves an orphaned .key that could fail or be clobbered on restart.
            SecureFileIO.writeOwnerOnly(regFile, ByteBuffer.allocate(4).putInt(registrationId).array());
            SecureFileIO.writeOwnerOnly(keyFile, encryptedKey);

            return new SignalIdentity(keyPair, registrationId);
        } catch (VaultLockedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to load or create Signal identity in " + dataDir, e);
        }
    }
}
