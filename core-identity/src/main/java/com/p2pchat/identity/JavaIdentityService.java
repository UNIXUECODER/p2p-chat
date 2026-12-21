package com.p2pchat.identity;

import com.p2pchat.model.security.KeyVaultCipher;
import com.p2pchat.model.security.SecureFileIO;
import com.p2pchat.model.security.VaultKeyManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.spec.EdECPrivateKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;

public class JavaIdentityService implements IdentityService {

    /** F-13b: longest accepted display name, in Unicode code points. */
    public static final int MAX_DISPLAY_NAME_LENGTH = 64;

    private static final String IDENTITY_KEY_PURPOSE = "identity.key";

    private final Path baseDir;
    private volatile byte[] vaultMasterKey;

    public JavaIdentityService(Path baseDir) {
        this(baseDir, null);
    }

    public JavaIdentityService(Path baseDir, byte[] vaultMasterKey) {
        this.baseDir = baseDir;
        this.vaultMasterKey = vaultMasterKey != null ? vaultMasterKey.clone() : null;
    }

    /** Supplies the unlocked 32-byte vault master key (used after {@code vault.unlock}). */
    public void setVaultMasterKey(byte[] vaultMasterKey) {
        if (vaultMasterKey != null && vaultMasterKey.length != KeyVaultCipher.MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("vaultMasterKey must be 32 bytes");
        }
        this.vaultMasterKey = vaultMasterKey != null ? vaultMasterKey.clone() : null;
    }

    @Override
    public boolean hasIdentity() {
        return Files.exists(baseDir.resolve("identity.pub"));
    }

    @Override
    public Identity createIdentity(String displayName) {
        validateDisplayName(displayName);
        try {
            Files.createDirectories(baseDir);

            KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
            KeyPair keyPair = kpg.generateKeyPair();

            byte[] publicKeyBytes = keyPair.getPublic().getEncoded();
            byte[] privateKeyBytes = keyPair.getPrivate().getEncoded();
            byte[] encryptedPrivateKey;
            try {
                encryptedPrivateKey = KeyVaultCipher.encryptWithMasterKey(
                        privateKeyBytes, resolveMasterKey(), IDENTITY_KEY_PURPOSE);
            } finally {
                Arrays.fill(privateKeyBytes, (byte) 0);
            }

            long createdAt = System.currentTimeMillis();
            byte[] metaBytes = (displayName + "\n" + createdAt).getBytes(StandardCharsets.UTF_8);

            // F-13b: hasIdentity() keys off identity.pub, so identity.pub must be the LAST file to
            // appear. Each file is written to a sibling .tmp and atomically renamed into place.
            SecureFileIO.writeOwnerOnly(baseDir.resolve("identity.key"), encryptedPrivateKey);
            SecureFileIO.writeAtomic(baseDir.resolve("identity.meta"), metaBytes);
            SecureFileIO.writeAtomic(baseDir.resolve("identity.pub"), publicKeyBytes);

            String peerId = derivePeerId(publicKeyBytes);
            return new Identity(peerId, displayName, publicKeyBytes, createdAt);

        } catch (GeneralSecurityException | IOException e) {
            throw new RuntimeException("Failed to create identity", e);
        }
    }

    private static void validateDisplayName(String displayName) {
        if (displayName == null) {
            throw new IllegalArgumentException("displayName must not be null");
        }
        if (displayName.codePointCount(0, displayName.length()) > MAX_DISPLAY_NAME_LENGTH) {
            throw new IllegalArgumentException(
                    "displayName is longer than " + MAX_DISPLAY_NAME_LENGTH + " characters");
        }
        displayName.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            if (type == Character.CONTROL || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                throw new IllegalArgumentException("displayName must not contain control or line-break characters");
            }
        });
    }

    @Override
    public Identity loadIdentity() throws IdentityNotFoundException {
        if (!hasIdentity()) {
            throw new IdentityNotFoundException("No identity found in " + baseDir);
        }
        try {
            byte[] publicKeyBytes = Files.readAllBytes(baseDir.resolve("identity.pub"));
            String meta = Files.readString(baseDir.resolve("identity.meta"), StandardCharsets.UTF_8).stripTrailing();
            int separator = meta.lastIndexOf('\n');
            if (separator < 0) {
                throw new IllegalStateException("identity.meta in " + baseDir + " is malformed (no createdAt line)");
            }
            String displayName = meta.substring(0, separator);
            long createdAt;
            try {
                createdAt = Long.parseLong(meta.substring(separator + 1).strip());
            } catch (NumberFormatException e) {
                throw new IllegalStateException("identity.meta in " + baseDir + " is malformed (createdAt is not a number)", e);
            }
            String peerId = derivePeerId(publicKeyBytes);
            return new Identity(peerId, displayName, publicKeyBytes, createdAt);
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new RuntimeException("Failed to load identity", e);
        }
    }

    @Override
    public byte[] rawPrivateKeySeed() {
        if (!hasIdentity()) {
            throw new IllegalStateException("No identity found in " + baseDir + " — call createIdentity() first");
        }
        Path keyFile = baseDir.resolve("identity.key");
        byte[] pkcs8Bytes = null;
        try {
            byte[] onDisk = Files.readAllBytes(keyFile);
            byte[] masterKey = resolveMasterKey();
            if (KeyVaultCipher.isEncryptedEnvelope(onDisk)) {
                pkcs8Bytes = KeyVaultCipher.decryptWithMasterKey(onDisk, masterKey, IDENTITY_KEY_PURPOSE);
            } else {
                // Legacy plaintext PKCS#8 identity.key from older builds: validate first, then
                // transparently migrate on disk to an AES-256-GCM P2PV envelope.
                pkcs8Bytes = onDisk;
            }
            KeyFactory keyFactory = KeyFactory.getInstance("Ed25519");
            PrivateKey privateKey = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(pkcs8Bytes));
            EdECPrivateKeySpec edSpec = keyFactory.getKeySpec(privateKey, EdECPrivateKeySpec.class);
            byte[] seed = edSpec.getBytes();
            if (!KeyVaultCipher.isEncryptedEnvelope(onDisk)) {
                byte[] encrypted = KeyVaultCipher.encryptWithMasterKey(pkcs8Bytes, masterKey, IDENTITY_KEY_PURPOSE);
                SecureFileIO.writeOwnerOnly(keyFile, encrypted);
            }
            return seed;
        } catch ( com.p2pchat.model.security.VaultLockedException e ) {
            throw e;
        } catch (GeneralSecurityException | IOException e) {
            throw new RuntimeException("Failed to extract raw private key seed", e);
        } finally {
            if (pkcs8Bytes != null) {
                Arrays.fill(pkcs8Bytes, (byte) 0);
            }
        }
    }

    private byte[] resolveMasterKey() {
        byte[] explicit = this.vaultMasterKey;
        if (explicit != null) {
            return explicit;
        }
        return VaultKeyManager.loadOrCreateUnlockedMasterKey(baseDir);
    }

    private String derivePeerId(byte[] publicKeyBytes) throws NoSuchAlgorithmException {
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        byte[] hash = sha256.digest(publicKeyBytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
