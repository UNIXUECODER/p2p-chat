package com.p2pchat.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Track A-3 (pre-m6h-hardening-plan.md): {@link MigrationRunner} took a resource root and
 * migration list as constructor parameters instead of hardcoded static fields, specifically so
 * {@code relay-server}'s own spool schema can reuse this class's transaction/rollback/apply-once
 * logic against its own, entirely separate database file. Two things worth proving here, not
 * just reading: the no-arg constructor is genuinely unchanged behavior (zero regression for
 * every existing caller), and the parameterized constructor genuinely works end to end against a
 * real classpath resource and a real SQLite connection, not just compiles.
 */
class MigrationRunnerTest {

    @Test
    void noArgConstructorStillAppliesCoreStoragesOwnFourMigrations(@TempDir Path tempDir) throws Exception {
        // Goes through the real SqliteDatabase.openOrCreate entry point every existing caller
        // (SqliteStorageService, every node-daemon Main) actually uses — not a hand-built
        // Connection — so this is a genuine regression test for the refactor, not just a check
        // that the no-arg constructor happens to exist.
        try (SqliteDatabase database = SqliteDatabase.openOrCreate(tempDir)) {
            try (Statement statement = database.connection().createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT MAX(version) AS v FROM schema_migrations")) {
                resultSet.next();
                assertThat(resultSet.getInt("v")).isEqualTo(12);
            }
        }
    }

    @Test
    void parameterizedConstructorAppliesACompletelySeparateMigrationSet(@TempDir Path tempDir) throws Exception {
        String dbPath = tempDir.resolve("standalone-test.sqlite").toString();
        MigrationRunner runner = new MigrationRunner("/db/test-migration/", List.of("V001__widgets.sql"));

        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            runner.migrate(connection);

            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO widgets (name) VALUES ('gadget')");
            }
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT name FROM widgets")) {
                resultSet.next();
                assertThat(resultSet.getString("name")).isEqualTo("gadget");
            }

            // Re-running migrate() on an already-migrated connection must stay a no-op, the same
            // guarantee the no-arg path already gives — not a new promise this constructor needs
            // to prove separately, but worth confirming it isn't accidentally lost.
            runner.migrate(connection);
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT MAX(version) AS v FROM schema_migrations")) {
                resultSet.next();
                assertThat(resultSet.getInt("v")).isEqualTo(1);
            }
        }
    }

    @Test
    void aMigrationWithSemicolonsInCommentsStringsAndATriggerAppliesCorrectly(@TempDir Path tempDir) throws Exception {
        // F-13c: the fixture contains a ";" in a line comment, a block comment, a string default,
        // an escaped-quote literal and a multi-statement trigger body. The old String.split(";")
        // runner cut every one of those in half.
        MigrationRunner runner = new MigrationRunner("/db/test-migration/", List.of("V001__tricky_semicolons.sql"));

        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("t.sqlite"))) {
            runner.migrate(connection);

            try (Statement statement = connection.createStatement();
                 ResultSet items = statement.executeQuery("SELECT name FROM items")) {
                assertThat(items.next()).isTrue();
                assertThat(items.getString("name")).isEqualTo("it's a semi;colon");
            }
            // The trigger really was created whole: inserting into items wrote an audit row.
            try (Statement statement = connection.createStatement();
                 ResultSet audit = statement.executeQuery("SELECT note FROM audit")) {
                assertThat(audit.next()).isTrue();
                assertThat(audit.getString("note")).isEqualTo("inserted; it's a semi;colon");
            }
        }
    }

    @Test
    void everyDefaultMigrationAppliesToAFreshDatabaseAndTheSplitterAgreesWithTheLegacySplit(@TempDir Path tempDir) throws Exception {
        // Guards the real scripts: they must still apply, and none of them may produce a different
        // statement list under the new splitter than they did under the old naive split -- i.e. the
        // change cannot alter what any shipped migration does.
        for (String script : List.of("V001__init.sql", "V002__signal_store.sql",
                "V003__kyber_base_key_replay.sql", "V004__peer_routes.sql",
                "V005__prekey_lifecycle.sql", "V006__identity_binding.sql",
                "V007__outbox.sql", "V008__trust_replies_and_transfers.sql", "V009__contact_handles.sql",
                "V010__consumed_prekeys.sql",
                "V011__transfer_resume.sql",
                "V012__contact_acceptance.sql")) {
            String sql = new String(MigrationRunner.class.getResourceAsStream("/db/migration/" + script).readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            List<String> legacy = java.util.Arrays.stream(sql.split(";")).map(String::trim).filter(x -> !x.isEmpty()).toList();
            assertThat(SqlScriptSplitter.split(sql)).as(script).isEqualTo(legacy);
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("fresh.sqlite"))) {
            new MigrationRunner().migrate(connection);
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT MAX(version) AS v FROM schema_migrations")) {
                resultSet.next();
                assertThat(resultSet.getInt("v")).isEqualTo(12);
            }
        }
    }

    @Test
    void separateMigrationSetsDoNotInterfere(@TempDir Path tempDir) throws Exception {
        // core-storage's own migrations and a completely unrelated custom set, run against two
        // separate database files, must not share state or schema in any way -- the whole point
        // of this refactor is that relay-server's spool is its own isolated thing.
        try (SqliteDatabase coreStorageDb = SqliteDatabase.openOrCreate(tempDir.resolve("core"))) {
            String relayDbPath = tempDir.resolve("relay.sqlite").toString();
            try (Connection relayConnection = DriverManager.getConnection("jdbc:sqlite:" + relayDbPath)) {
                new MigrationRunner("/db/test-migration/", List.of("V001__widgets.sql")).migrate(relayConnection);

                try (Statement statement = coreStorageDb.connection().createStatement();
                     ResultSet resultSet = statement.executeQuery("SELECT MAX(version) AS v FROM schema_migrations")) {
                    resultSet.next();
                    assertThat(resultSet.getInt("v")).isEqualTo(12);
                }
                try (Statement statement = relayConnection.createStatement();
                     ResultSet resultSet = statement.executeQuery("SELECT MAX(version) AS v FROM schema_migrations")) {
                    resultSet.next();
                    assertThat(resultSet.getInt("v")).isEqualTo(1);
                }
            }
        }
    }
}
