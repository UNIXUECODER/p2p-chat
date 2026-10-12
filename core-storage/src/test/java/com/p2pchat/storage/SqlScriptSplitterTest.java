package com.p2pchat.storage;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-13c (pre-m6h-hardening-plan.md): MigrationRunner used to split scripts with String.split(";"),
 * which breaks on a semicolon inside a comment, a string literal or a trigger body. It worked only
 * because no existing script happened to contain one.
 */
class SqlScriptSplitterTest {

    private static List<String> split(String script) {
        return SqlScriptSplitter.split(script);
    }

    @Test
    void splitsPlainStatementsAndDropsEmptyOnes() {
        assertThat(split("CREATE TABLE a (x INT);\n\n CREATE TABLE b (y INT);;  "))
                .containsExactly("CREATE TABLE a (x INT)", "CREATE TABLE b (y INT)");
    }

    @Test
    void aFinalStatementWithoutATrailingSemicolonIsKept() {
        assertThat(split("SELECT 1; SELECT 2")).containsExactly("SELECT 1", "SELECT 2");
    }

    @Test
    void aSemicolonInALineCommentDoesNotSplit() {
        assertThat(split("SELECT 1 -- not the end; really\n, 2;"))
                .containsExactly("SELECT 1 -- not the end; really\n, 2");
    }

    @Test
    void aSemicolonInABlockCommentDoesNotSplit() {
        assertThat(split("SELECT /* a; b; */ 1;")).containsExactly("SELECT /* a; b; */ 1");
    }

    @Test
    void aSemicolonInAStringLiteralDoesNotSplitIncludingEscapedQuotes() {
        assertThat(split("INSERT INTO t VALUES ('a;b', 'it''s; ok');"))
                .containsExactly("INSERT INTO t VALUES ('a;b', 'it''s; ok')");
    }

    @Test
    void semicolonsInQuotedIdentifiersDoNotSplit() {
        assertThat(split("CREATE TABLE \"we;ird\" ([col;umn] INT, `back;tick` INT);"))
                .containsExactly("CREATE TABLE \"we;ird\" ([col;umn] INT, `back;tick` INT)");
    }

    @Test
    void commentMarkersInsideStringsAreNotComments() {
        // "--" and "/*" inside a literal must not start a comment that swallows the real ";".
        assertThat(split("SELECT '--', '/*'; SELECT 2;")).containsExactly("SELECT '--', '/*'", "SELECT 2");
    }

    @Test
    void aTriggerBodyIsOneStatementEvenWithSeveralInnerStatements() {
        String trigger = "CREATE TRIGGER t AFTER INSERT ON a BEGIN INSERT INTO b VALUES (1); UPDATE b SET x = 2; END";
        assertThat(split(trigger + "; SELECT 1;")).containsExactly(trigger, "SELECT 1");
    }

    @Test
    void caseExpressionsInsideATriggerDoNotEndItEarly() {
        String trigger = "CREATE TRIGGER t AFTER INSERT ON a BEGIN "
                + "UPDATE b SET x = CASE WHEN y = 1 THEN 2 ELSE 3 END; "
                + "DELETE FROM c; END";
        assertThat(split(trigger + ";")).containsExactly(trigger);
    }

    @Test
    void triggerDetectionIsCaseInsensitiveAndHandlesTemp() {
        String trigger = "create temp trigger t after insert on a begin select 1; select 2; end";
        assertThat(split(trigger + "; select 3;")).containsExactly(trigger, "select 3");
    }

    @Test
    void identifiersThatMerelyContainBeginOrEndDoNotConfuseIt() {
        // end_date / begin_at are identifiers, not keywords; and a plain BEGIN TRANSACTION is not a trigger.
        assertThat(split("CREATE TABLE e (end_date INT, begin_at INT); SELECT end_date FROM e;"))
                .containsExactly("CREATE TABLE e (end_date INT, begin_at INT)", "SELECT end_date FROM e");
    }

    @Test
    void textThatIsOnlyCommentsAndWhitespaceProducesNoStatement() {
        assertThat(split("SELECT 1;\n-- trailing note\n/* and another */\n")).containsExactly("SELECT 1");
        assertThat(split("-- nothing here\n")).isEmpty();
    }

    @Test
    void anUnterminatedStringOrBlockCommentFailsLoudlyInsteadOfSwallowingTheRestOfTheScript() {
        assertThatThrownBy(() -> split("INSERT INTO t VALUES ('oops);\nSELECT 1;"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unterminated");
        assertThatThrownBy(() -> split("SELECT 1; /* never closed ; SELECT 2;"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unterminated");
    }
}
