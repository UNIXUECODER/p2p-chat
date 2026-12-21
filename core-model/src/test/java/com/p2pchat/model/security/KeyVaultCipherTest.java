package com.p2pchat.model.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyVaultCipherTest {

    @Test
    void masterKeyEncryptionRoundTripsAndRejectsPurposeOrCiphertextTampering() {
        byte[] masterKey = KeyVaultCipher.randomBytes(KeyVaultCipher.MASTER_KEY_BYTES);
        byte[] plaintext = "ed25519-private-key-material".getBytes(StandardCharsets.UTF_8);

        byte[] encrypted = KeyVaultCipher.encryptWithMasterKey(plaintext, masterKey, "identity.key");
        assertThat(KeyVaultCipher.isEncryptedEnvelope(encrypted)).isTrue();
        assertThat(KeyVaultCipher.inspectMode(encrypted)).isEqualTo(KeyVaultCipher.MODE_MASTER_KEY);
        assertThat(KeyVaultCipher.decryptWithMasterKey(encrypted, masterKey, "identity.key"))
                .isEqualTo(plaintext);

        // Cross-file key swap (wrong purpose AAD) must fail GCM authentication
        assertThatThrownBy(() -> KeyVaultCipher.decryptWithMasterKey(encrypted, masterKey, "signal-identity.key"))
                .isInstanceOf(VaultLockedException.class);

        // Bit flip in ciphertext/tag must fail GCM authentication
        byte[] tampered = encrypted.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertThatThrownBy(() -> KeyVaultCipher.decryptWithMasterKey(tampered, masterKey, "identity.key"))
                .isInstanceOf(VaultLockedException.class);
    }

    @Test
    void passphraseEncryptionRoundTripsAndRejectsWrongPassphrase() {
        byte[] plaintext = KeyVaultCipher.randomBytes(32);
        char[] passphrase = "correct-horse-battery-staple".toCharArray();

        byte[] encrypted = KeyVaultCipher.encryptWithPassphrase(plaintext, passphrase, "vault.master", 10_000);
        assertThat(KeyVaultCipher.isEncryptedEnvelope(encrypted)).isTrue();
        assertThat(KeyVaultCipher.inspectMode(encrypted)).isEqualTo(KeyVaultCipher.MODE_PASSPHRASE);

        assertThat(KeyVaultCipher.decryptWithPassphrase(encrypted, passphrase, "vault.master"))
                .isEqualTo(plaintext);

        assertThatThrownBy(() -> KeyVaultCipher.decryptWithPassphrase(
                encrypted, "wrong-passphrase".toCharArray(), "vault.master"))
                .isInstanceOf(VaultLockedException.class);
    }

    @Test
    void legacyPlaintextPkcs8AndProtobufBytesAreRecognizedAsUnencrypted() {
        byte[] legacyPkcs8 = new byte[]{0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05};
        byte[] legacySignalProtobuf = new byte[]{0x0a, 0x21, 0x05, 0x11, 0x22, 0x33};
        assertThat(KeyVaultCipher.isEncryptedEnvelope(legacyPkcs8)).isFalse();
        assertThat(KeyVaultCipher.isEncryptedEnvelope(legacySignalProtobuf)).isFalse();
    }

    @Test
    void vaultKeyManagerSupportsUnlockedDefaultPassphraseLockingRotationAndRemoval(@TempDir Path tempDir) {
        assertThat(VaultKeyManager.isPassphraseProtected(tempDir)).isFalse();

        byte[] initialMasterKey = VaultKeyManager.loadOrCreateUnlockedMasterKey(tempDir);
        assertThat(initialMasterKey).hasSize(32);
        assertThat(VaultKeyManager.loadOrCreateUnlockedMasterKey(tempDir)).isEqualTo(initialMasterKey);

        // Lock under passphrase (using 10_000 iterations for fast unit test)
        VaultKeyManager.rewrapMasterKey(tempDir, initialMasterKey, "super-secret-123".toCharArray(), 10_000);
        assertThat(VaultKeyManager.isPassphraseProtected(tempDir)).isTrue();

        assertThatThrownBy(() -> VaultKeyManager.loadOrCreateUnlockedMasterKey(tempDir))
                .isInstanceOf(VaultLockedException.class);
        assertThatThrownBy(() -> VaultKeyManager.unlockWithPassphrase(tempDir, "wrong-pass".toCharArray()))
                .isInstanceOf(VaultLockedException.class);

        byte[] unlocked = VaultKeyManager.unlockWithPassphrase(tempDir, "super-secret-123".toCharArray());
        assertThat(unlocked).isEqualTo(initialMasterKey);

        // Rotate passphrase while preserving the underlying 32-byte master key
        VaultKeyManager.rewrapMasterKey(tempDir, unlocked, "rotated-passphrase-456".toCharArray(), 10_000);
        assertThat(VaultKeyManager.unlockWithPassphrase(tempDir, "rotated-passphrase-456".toCharArray()))
                .isEqualTo(initialMasterKey);

        // Remove passphrase lock -> reverts to transparent OS-ACL-protected mode with the same master key
        VaultKeyManager.rewrapMasterKey(tempDir, unlocked, null, 10_000);
        assertThat(VaultKeyManager.isPassphraseProtected(tempDir)).isFalse();
        assertThat(VaultKeyManager.loadOrCreateUnlockedMasterKey(tempDir)).isEqualTo(initialMasterKey);
    }
}
