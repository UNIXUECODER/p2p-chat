package com.p2pchat.model.security;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Cross-platform atomic, owner-only file I/O for private keys, vault master keys, auth tokens,
 * and SQLite databases.
 *
 * <ul>
 *   <li>On POSIX filesystems (Linux, macOS), files are created with {@code 0600} ({@code rw-------})
 *       at creation time and explicitly tightened via {@link Files#setPosixFilePermissions}.
 *   <li>On Windows NTFS filesystems supporting {@link AclFileAttributeView}, inherited world/group
 *       DACL entries ({@code Everyone}, {@code BUILTIN\Users}, {@code Authenticated Users}) are
 *       replaced with explicit {@link AclEntryType#ALLOW} entries strictly for the file owner (and
 *       the current JVM process principal if distinct, e.g. under elevated administrative shells).
 * </ul>
 */
public final class SecureFileIO {

    private static final Set<PosixFilePermission> POSIX_OWNER_ONLY =
            PosixFilePermissions.fromString("rw-------");

    private SecureFileIO() {
    }

    /**
     * Atomically writes {@code bytes} to {@code target} via a sibling {@code .tmp} file with
     * owner-only permissions applied before any secret bytes reach disk.
     */
    public static void writeOwnerOnly(Path target, byte[] bytes) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");

        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            writeDirectOwnerOnly(temporary, bytes);
            moveReplacing(temporary, target);
            restrictOwnerOnly(target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Atomically writes non-secret {@code bytes} to {@code target} via a sibling {@code .tmp} file.
     */
    public static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");

        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.write(temporary, bytes);
            moveReplacing(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Pre-creates {@code target} as an empty owner-only file if it does not exist yet, and
     * enforces owner-only permissions if it already exists. Used before SQLite JDBC opens a DB file.
     */
    public static void preCreateOwnerOnly(Path target) throws IOException {
        Objects.requireNonNull(target, "target");

        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        if (!Files.exists(target)) {
            if (supportsPosix(target)) {
                FileAttribute<Set<PosixFilePermission>> attr =
                        PosixFilePermissions.asFileAttribute(POSIX_OWNER_ONLY);
                Files.createFile(target, attr);
            } else {
                Files.createFile(target);
            }
        }
        restrictOwnerOnly(target);
    }

    /**
     * Tightens permissions on an existing file to owner-only on POSIX ({@code 0600}) or Windows
     * NTFS ({@link AclFileAttributeView}).
     */
    public static void restrictOwnerOnly(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        if (!Files.exists(path)) {
            return;
        }
        if (supportsPosix(path)) {
            Files.setPosixFilePermissions(path, POSIX_OWNER_ONLY);
            return;
        }
        if (supportsAcl(path)) {
            applyWindowsOwnerOnlyAcl(path);
        }
    }

    private static void writeDirectOwnerOnly(Path path, byte[] bytes) throws IOException {
        if (supportsPosix(path)) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(POSIX_OWNER_ONLY);
            try (SeekableByteChannel channel = Files.newByteChannel(
                    path,
                    EnumSet.of(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE),
                    attr)) {
                writeFully(channel, bytes);
            }
            Files.setPosixFilePermissions(path, POSIX_OWNER_ONLY);
            return;
        }

        // Non-POSIX (Windows): create empty file, lock down its DACL before writing secret bytes,
        // then write payload through an existing-file channel.
        Files.deleteIfExists(path);
        Files.createFile(path);
        restrictOwnerOnly(path);
        try (SeekableByteChannel channel = Files.newByteChannel(
                path,
                EnumSet.of(StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE))) {
            writeFully(channel, bytes);
        }
    }

    private static void applyWindowsOwnerOnlyAcl(Path path) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (view == null) {
            return;
        }
        UserPrincipal owner = view.getOwner();
        if (owner == null) {
            return;
        }

        List<AclEntry> entries = new ArrayList<>(2);
        entries.add(fullControlEntry(owner));

        // Under elevated Windows Administrator terminals, newly created files can be owned by
        // BUILTIN\Administrators while the running user principal is distinct. Including the
        // current process user prevents locking the running daemon out of its own files while
        // still stripping Everyone / BUILTIN\Users / other local accounts.
        String currentUserName = System.getProperty("user.name");
        if (currentUserName != null && !currentUserName.isBlank()) {
            try {
                UserPrincipal currentUser = path.getFileSystem()
                        .getUserPrincipalLookupService()
                        .lookupPrincipalByName(currentUserName);
                if (currentUser != null && !currentUser.equals(owner)) {
                    entries.add(fullControlEntry(currentUser));
                }
            } catch (IOException | UnsupportedOperationException ignored) {
                // Fall back to owner-only entry when principal lookup is unavailable.
            }
        }

        view.setAcl(entries);
    }

    private static AclEntry fullControlEntry(UserPrincipal principal) {
        return AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(principal)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build();
    }

    private static void writeFully(SeekableByteChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean supportsPosix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    private static boolean supportsAcl(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("acl");
    }
}
