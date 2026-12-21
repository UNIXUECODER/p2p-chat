package com.p2pchat.model.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SecureFileIOTest {

    @Test
    void writeOwnerOnlyPersistsExactBytesAndLeavesNoTempFile(@TempDir Path tempDir) throws Exception {
        Path secretFile = tempDir.resolve("nested").resolve("secret.key");
        byte[] payload = "top-secret-ed25519-key".getBytes(StandardCharsets.UTF_8);

        SecureFileIO.writeOwnerOnly(secretFile, payload);

        assertThat(secretFile).exists();
        assertThat(Files.readAllBytes(secretFile)).isEqualTo(payload);
        assertThat(secretFile.resolveSibling("secret.key.tmp")).doesNotExist();

        // Overwrite atomically
        byte[] updated = "rotated-secret-key".getBytes(StandardCharsets.UTF_8);
        SecureFileIO.writeOwnerOnly(secretFile, updated);
        assertThat(Files.readAllBytes(secretFile)).isEqualTo(updated);
    }

    @Test
    void writeOwnerOnlyRestrictsWindowsNtfsDaclToOwnerAndCurrentProcessPrincipal(@TempDir Path tempDir) throws Exception {
        assumeTrue(tempDir.getFileSystem().supportedFileAttributeViews().contains("acl")
                        && !tempDir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "Windows NTFS ACL view required");

        Path secretFile = tempDir.resolve("windows-secret.key");
        SecureFileIO.writeOwnerOnly(secretFile, new byte[]{1, 2, 3, 4});

        AclFileAttributeView view = Files.getFileAttributeView(secretFile, AclFileAttributeView.class);
        assertThat(view).isNotNull();
        UserPrincipal owner = view.getOwner();
        List<AclEntry> acl = view.getAcl();

        assertThat(acl).isNotEmpty().hasSizeBetween(1, 2);
        assertThat(acl).allMatch(entry -> entry.type() == AclEntryType.ALLOW);

        Set<String> allowedNames = acl.stream()
                .map(entry -> entry.principal().getName().toLowerCase())
                .collect(Collectors.toSet());
        assertThat(allowedNames).contains(owner.getName().toLowerCase());
        // Inherited broad Windows principals must be stripped from the DACL.
        assertThat(allowedNames).noneMatch(name ->
                name.endsWith("\\everyone")
                        || name.equals("everyone")
                        || name.endsWith("\\users")
                        || name.endsWith("\\authenticated users"));
    }

    @Test
    void writeOwnerOnlyApplies0600OnPosix(@TempDir Path tempDir) throws Exception {
        assumeTrue(tempDir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "POSIX file permissions required");

        Path secretFile = tempDir.resolve("posix-secret.key");
        SecureFileIO.writeOwnerOnly(secretFile, new byte[]{9, 8, 7});

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(secretFile)))
                .isEqualTo("rw-------");
    }

    @Test
    void preCreateOwnerOnlyCreatesEmptyRestrictedFileAndPreservesExistingContent(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("p2p-chat.sqlite");
        SecureFileIO.preCreateOwnerOnly(dbFile);
        assertThat(dbFile).exists();
        assertThat(Files.size(dbFile)).isZero();

        byte[] existing = "SQLite format 3".getBytes(StandardCharsets.UTF_8);
        Files.write(dbFile, existing);
        SecureFileIO.preCreateOwnerOnly(dbFile);
        assertThat(Files.readAllBytes(dbFile)).isEqualTo(existing);
    }
}
