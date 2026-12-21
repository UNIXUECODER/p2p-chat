package com.p2pchat.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-13b (pre-m6h-hardening-plan.md): identity.meta is a newline-delimited file, so a display name
 * containing a newline used to corrupt it; and identity.pub -- the file hasIdentity() keys off --
 * used to be written FIRST, so a failure part-way through left a "half identity" that was never
 * repaired. Each test fails on the pre-fix code (R-5).
 */
class JavaIdentityServiceRobustnessTest {

    // ---- display-name validation ----

    @Test
    void rejectsDisplayNamesContainingControlOrLineSeparatorCharacters(@TempDir Path dir) {
        for (String bad : List.of("Ali\nce", "Ali\rce", "Ali\r\nce", "Ali\tce", "Ali\u0000ce",
                "Ali\u2028ce", "Ali\u2029ce", "\u0085Alice")) {
            JavaIdentityService service = new JavaIdentityService(dir);
            assertThatThrownBy(() -> service.createIdentity(bad))
                    .as("name %s", bad.replace("\n", "\\n"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(service.hasIdentity()).as("a rejected name must not create anything").isFalse();
        }
    }

    @Test
    void rejectsNullAndOverlongDisplayNames(@TempDir Path dir) {
        JavaIdentityService service = new JavaIdentityService(dir);
        assertThatThrownBy(() -> service.createIdentity(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createIdentity("a".repeat(JavaIdentityService.MAX_DISPLAY_NAME_LENGTH + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.hasIdentity()).isFalse();
    }

    @Test
    void acceptsANameExactlyAtTheLengthLimitAndOrdinaryUnicode(@TempDir Path dir) throws Exception {
        JavaIdentityService service = new JavaIdentityService(dir);
        String maxName = "a".repeat(JavaIdentityService.MAX_DISPLAY_NAME_LENGTH);
        assertThat(service.createIdentity(maxName).displayName()).isEqualTo(maxName);

        // Accents, CJK, emoji and a ZWJ family-emoji sequence are all legitimate names.
        for (String ok : List.of("Zoë", "山田太郎", "Sam 🙂", "👩\u200D👩\u200D👧")) {
            Path sub = dir.resolve("n" + Math.abs(ok.hashCode()));
            JavaIdentityService s = new JavaIdentityService(sub);
            s.createIdentity(ok);
            assertThat(s.loadIdentity().displayName()).isEqualTo(ok);
        }
    }

    @Test
    void lengthIsCountedInCodePointsNotUtf16Units(@TempDir Path dir) {
        // 64 emoji = 128 UTF-16 chars but 64 code points: must be accepted.
        String name = "🙂".repeat(JavaIdentityService.MAX_DISPLAY_NAME_LENGTH);
        assertThat(new JavaIdentityService(dir).createIdentity(name).displayName()).isEqualTo(name);
    }

    // ---- identity.meta parsing: existing files stay readable ----

    @Test
    void loadsALegacyMetaFileWhoseNameContainsNewlinesByParsingFromTheLastNewline(@TempDir Path dir) throws Exception {
        JavaIdentityService service = new JavaIdentityService(dir);
        service.createIdentity("Alice");
        // What an older build wrote for the name "Ali\nce": the name's own newline plus the separator.
        Files.writeString(dir.resolve("identity.meta"), "Ali\nce\n12345", StandardCharsets.UTF_8);

        Identity loaded = service.loadIdentity();

        assertThat(loaded.displayName()).isEqualTo("Ali\nce");
        assertThat(loaded.createdAt()).isEqualTo(12345L);
    }

    @Test
    void toleratesATrailingNewlineInMeta(@TempDir Path dir) throws Exception {
        JavaIdentityService service = new JavaIdentityService(dir);
        service.createIdentity("Alice");
        Files.writeString(dir.resolve("identity.meta"), "Alice\n12345\n", StandardCharsets.UTF_8);

        assertThat(service.loadIdentity().displayName()).isEqualTo("Alice");
        assertThat(service.loadIdentity().createdAt()).isEqualTo(12345L);
    }

    @Test
    void aMalformedMetaFileFailsWithAMessageNamingTheFile(@TempDir Path dir) throws Exception {
        JavaIdentityService service = new JavaIdentityService(dir);
        service.createIdentity("Alice");
        Files.writeString(dir.resolve("identity.meta"), "no-separator-here", StandardCharsets.UTF_8);

        assertThatThrownBy(service::loadIdentity)
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("identity.meta");
    }

    // ---- creation is not observable half-done ----

    @Test
    void aFailurePartWayThroughCreationLeavesNoHalfIdentity(@TempDir Path dir) throws Exception {
        // An un-replaceable directory where identity.meta must go makes creation fail AFTER the
        // key has been generated. hasIdentity() keys off identity.pub, so the contract is that
        // identity.pub is written last: a failure before that point leaves hasIdentity() false.
        Path metaAsDirectory = dir.resolve("identity.meta");
        Files.createDirectories(metaAsDirectory);
        Files.writeString(metaAsDirectory.resolve("blocker"), "x");
        JavaIdentityService service = new JavaIdentityService(dir);

        assertThatThrownBy(() -> service.createIdentity("Alice")).isInstanceOf(RuntimeException.class);

        assertThat(service.hasIdentity()).isFalse();
    }

    @Test
    void creationCanRecoverFromLeftoverPartialFiles(@TempDir Path dir) throws Exception {
        // As if a previous run died after writing the key and meta but before the public key.
        Files.write(dir.resolve("identity.key"), new byte[] {1, 2, 3});
        Files.writeString(dir.resolve("identity.meta"), "Old\n1", StandardCharsets.UTF_8);
        JavaIdentityService service = new JavaIdentityService(dir);
        assertThat(service.hasIdentity()).isFalse();

        Identity created = service.createIdentity("Alice");

        assertThat(service.hasIdentity()).isTrue();
        assertThat(service.loadIdentity().peerId()).isEqualTo(created.peerId());
        assertThat(service.rawPrivateKeySeed()).hasSize(32);
    }

    @Test
    void noTemporaryFilesRemainAfterCreation(@TempDir Path dir) throws Exception {
        new JavaIdentityService(dir).createIdentity("Alice");

        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString()).toList())
                    .containsExactlyInAnyOrder("identity.key", "identity.meta", "identity.pub", "vault.master");
        }
    }

    @Test
    void identityKeyIsEncryptedAtRestAndLegacyPlaintextAutoMigrates(@TempDir Path dir) throws Exception {
        JavaIdentityService service = new JavaIdentityService(dir);
        service.createIdentity("Alice");
        byte[] expectedSeed = service.rawPrivateKeySeed();

        byte[] onDisk = Files.readAllBytes(dir.resolve("identity.key"));
        assertThat(com.p2pchat.model.security.KeyVaultCipher.isEncryptedEnvelope(onDisk)).isTrue();

        // Simulate a legacy plaintext PKCS#8 identity.key from an older build
        java.security.KeyPair legacyKp = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] legacyPkcs8 = legacyKp.getPrivate().getEncoded();
        assertThat(com.p2pchat.model.security.KeyVaultCipher.isEncryptedEnvelope(legacyPkcs8)).isFalse();

        Path legacyDir = dir.resolve("legacy");
        Files.createDirectories(legacyDir);
        Files.write(legacyDir.resolve("identity.key"), legacyPkcs8);
        Files.writeString(legacyDir.resolve("identity.meta"), "Legacy\n1000", StandardCharsets.UTF_8);
        Files.write(legacyDir.resolve("identity.pub"), legacyKp.getPublic().getEncoded());

        JavaIdentityService legacyService = new JavaIdentityService(legacyDir);
        byte[] migratedSeed = legacyService.rawPrivateKeySeed();
        assertThat(migratedSeed).hasSize(32).isNotEqualTo(expectedSeed);
        assertThat(com.p2pchat.model.security.KeyVaultCipher.isEncryptedEnvelope(
                Files.readAllBytes(legacyDir.resolve("identity.key")))).isTrue();
        assertThat(legacyService.rawPrivateKeySeed()).isEqualTo(migratedSeed);
    }
}
