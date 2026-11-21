package com.aigreentick.migration.steps.messaging;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ExistingConversationSummaryTest {

    private static final String SQL = ExistingConversationSummary.statement("`t`.`conversations`", "`t`.`messages`",
            "`m`.`mig_conversation`", " AND x.project_id IN (438)");

    @Test
    void readsOnlyConversationsThatAlreadyExistedInScope() {
        assertTrue(SQL.contains("`m`.`mig_conversation` x ON x.conversation_id = m.conversation_id AND x.inserted = 0 AND x.project_id IN (438)"));
        assertFalse(SQL.contains("inserted = 1"));
    }

    @Test
    void setOnlyCopiesFromTheDerivedTable() {
        // MySQL does not order the assignments of a multi-table UPDATE: none may read a column another one writes
        String set = SQL.substring(SQL.lastIndexOf(" SET ") + 5, SQL.lastIndexOf(" WHERE "));
        for (String assignment : set.split(", ")) {
            String[] sides = assignment.split(" = ");
            String column = sides[0].substring(2);
            assertTrue(sides[1].equals("d." + column) || sides[1].equals("c.updated_at"), assignment);
        }
        assertTrue(SQL.startsWith("UPDATE /*+ NO_MERGE(d) */ `t`.`conversations` c JOIN ("));
        assertTrue(SQL.endsWith("WHERE d.changed = 1"));
    }

    @Test
    void campaignMessagesAreNeitherRepliesNorPreferredAsTheLastMessage() {
        assertTrue(SQL.contains("m.direction = 'OUTBOUND' AND m.campaign_id IS NULL THEN m.created_at"));
        assertTrue(SQL.contains("ORDER BY (m.campaign_id IS NULL) DESC, m.created_at DESC, m.id DESC"));
        assertTrue(SQL.contains("nl.rn_live = 1 AND nl.campaign_id IS NULL"));
        assertTrue(SQL.contains("nl.created_at > cv.last_message_at"));
    }

    /** {@code -Dexisting-summary.sql=<file>} writes the statement out, to run it against a real MySQL. */
    @Test
    void writesTheStatementWhenAsked() throws Exception {
        String out = System.getProperty("existing-summary.sql");
        if (out == null) return;
        Files.writeString(Path.of(out), ExistingConversationSummary.statement("bf_test.conversations", "bf_test.messages",
                "bf_mig.mig_conversation", "") + ";\n");
    }
}
