package com.p2pchat.identity;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.spec.EdECPrivateKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.EnumSet;
import java.util.Set;

public class JavaIdentityService implements IdentityService {

    /** F-13b: longest accepted display name, in Unicode code points. */
    public static final int MAX_DISPLAY_NAME_LENGTH = 64;

    private final Path baseDir;

    public JavaIdentityService(Path baseDir) {
        this.baseDir = baseDir;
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
            long createdAt = System.currentTimeMillis();
            byte[] metaBytes = (displayName + "\n" + createdAt).getBytes(StandardCharsets.UTF_8);

            // F-13b: hasIdentity() keys off identity.pub, so identity.pub must be the LAST file to
            // appear. Each file is written to a temporary name and then moved into place, so no
            // reader ever sees a half-written file, and a failure at any earlier step leaves
            // hasIdentity() false (and the leftovers are simply overwritten by the next attempt).
            // Before this fix the public key was written first, so a failure writing the private
            // key or meta left an identity that "existed" but could never load.
            writeThenMove(baseDir.resolve("identity.key"), privateKeyBytes, true);
            writeThenMove(baseDir.resolve("identity.meta"), metaBytes, false);
            writeThenMove(baseDir.resolve("identity.pub"), publicKeyBytes, false);

            String peerId = derivePeerId(publicKeyBytes);
            return new Identity(peerId, displayName, publicKeyBytes, createdAt);

        } catch (GeneralSecurityException | IOException e) {
            throw new RuntimeException("Failed to create identity", e);
        }
    }

    /**
     * F-13b: identity.meta is {@code displayName + "\n" + createdAt}, so a name containing a line
     * break corrupts it. Rejects null, anything longer than {@link #MAX_DISPLAY_NAME_LENGTH} code
     * points, and control or line/paragraph-separator characters (which includes {@code \n},
     * {@code \r}, {@code \t}, NUL, NEL and U+2028/U+2029). Ordinary Unicode -- accents, CJK,
     * emoji, ZWJ sequences -- is accepted. Throws before anything is written, so a rejected name
     * never creates files. Unicode format characters (bidi overrides) are deliberately NOT
     * rejected here: they are a display-spoofing concern for the UI (finding C-4), and rejecting
     * the whole category would also reject the zero-width joiner that emoji sequences need.
     */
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
            // F-13b: split at the LAST newline, not the first. createdAt (digits) can never contain
            // one, so this stays correct for files written by older builds whose display name did.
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
        try {
            byte[] pkcs8Bytes = Files.readAllBytes(baseDir.resolve("identity.key"));
            KeyFactory keyFactory = KeyFactory.getInstance("Ed25519");
            PrivateKey privateKey = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(pkcs8Bytes));
            EdECPrivateKeySpec edSpec = keyFactory.getKeySpec(privateKey, EdECPrivateKeySpec.class);
            return edSpec.getBytes();
        } catch (GeneralSecurityException | IOException e) {
            throw new RuntimeException("Failed to extract raw private key seed", e);
        }
    }

    /**
     * Writes {@code bytes} to {@code path} with owner-only permissions ({@code rw-------} / 0600)
     * applied at file-creation time, not via a {@code chmod} afterward — a post-creation chmod
     * leaves a real (if narrow) window where the file exists on disk at default/umask
     * permissions before being locked down, which on a shared or multi-user machine is exactly
     * the exposure this exists to close. See pre-m6h-hardening-plan.md finding C-2.
     *
     * <p>On a filesystem that doesn't support POSIX permissions (Windows, most notably),
     * {@code PosixFilePermissions} isn't usable at all, and there's no direct JDK equivalent for
     * "owner-only" that works the same way — a real fix there means an ACL-based approach, which
     * is out of scope here. Falls back to a plain write and documents the gap rather than
     * throwing, matching the audit's own guidance: this is an interim measure ahead of the
     * OS-keychain integration already tracked as the real, full fix (see README, M0 section).
     */
    private static void writeOwnerOnly(Path path, byte[] bytes) throws IOException {
        if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.write(path, bytes); // documented gap on non-POSIX filesystems — see Javadoc above
            return;
        }
        Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rw-------");
        FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(ownerOnly);
        try (SeekableByteChannel channel = Files.newByteChannel(path,
                EnumSet.of(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE),
                attr)) {
            channel.write(ByteBuffer.wrap(bytes));
        }
    }

    /**
     * Writes {@code bytes} to a sibling temporary file, then moves it onto {@code target} with
     * {@link StandardCopyOption#ATOMIC_MOVE} (replacing any leftover from an earlier failed
     * attempt). The temporary file is created with owner-only permissions when {@code ownerOnly}
     * (a move preserves them), and is removed if anything fails.
     */
    private static void writeThenMove(Path target, byte[] bytes, boolean ownerOnly) throws IOException {
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            if (ownerOnly) {
                writeOwnerOnly(temporary, bytes);
            } else {
                Files.write(temporary, bytes);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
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
