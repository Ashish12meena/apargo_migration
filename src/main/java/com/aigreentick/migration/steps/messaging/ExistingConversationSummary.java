package com.aigreentick.migration.steps.messaging;

import com.aigreentick.migration.core.Db;
import com.aigreentick.migration.core.Sql;
import com.aigreentick.migration.core.StepContext;

import java.util.Map;

/**
 * Last-message fields of conversations that already existed on the server when the migration added messages to them
 * ({@code mig_conversation.inserted = 0}). The steps' own summary refreshes cover only conversations the migration
 * created, so an existing conversation that received old messages kept whatever it had. That included the empty
 * fields of a conversation a campaign had created before any message was sent, which then never matched an inbox
 * date filter.
 *
 * <p>These conversations belong to the live system, so the live rules apply, not the migration's own:
 * <ul>
 *   <li>Values only move forward: an existing later value always wins.</li>
 *   <li>A campaign message is never an agent's reply: it does not set {@code last_outbound_at}, and it moves the
 *       last-message fields only while {@code last_message_at} is still NULL (the live campaign send does the same,
 *       so a campaign does not lift old chats above the ones agents are working on). An empty conversation is filled
 *       from its newest message of any kind; a filled one moves only for a newer non-campaign message than the one
 *       it shows.</li>
 *   <li>Preview = text cut to 300 characters, or {@code [TYPE]} when there is no text.</li>
 *   <li>{@code created_at}, {@code updated_at} and the live sessions are left alone.</li>
 * </ul>
 *
 * <p>One statement. Every new value is computed in the derived table {@code d} (materialized, because it uses a
 * window function), and {@code SET} only copies from it: MySQL does not guarantee the order of assignments in a
 * multi-table UPDATE, so no assignment may read a column another one writes. Re-runnable: a second run changes nothing.
 */
final class ExistingConversationSummary {

    private ExistingConversationSummary() {
    }

    /** @return conversations changed */
    static int refresh(StepContext ctx) {
        Db db = ctx.db();
        Sql sql = ctx.sql();
        String statement = statement(sql.tgt("conversations"), sql.tgt("messages"), sql.mig("mig_conversation"),
                ctx.scope().sql("x.project_id"));
        int[] n = new int[1];
        ctx.tx().inTx(() -> n[0] = db.exec(statement, Map.of()));
        ctx.stats().entity("conversation").refreshed += n[0];
        return n[0];
    }

    /** The UPDATE, from the qualified table names and the project scope ({@code ""} for every project). */
    static String statement(String conversations, String messages, String migConversation, String scope) {
        // per message of an existing conversation: its newest overall (rn_any = 1), its newest non-campaign
        // (rn_live = 1 with campaign_id NULL), and the conversation's newest inbound / non-campaign outbound
        String newest = "WITH newest AS (SELECT m.conversation_id, m.id, m.direction, m.created_at, m.campaign_id, "
                + "COALESCE(NULLIF(LEFT(m.body_text, 300), ''), CONCAT('[', m.message_type, ']')) AS preview, "
                + "MAX(CASE WHEN m.direction = 'INBOUND' THEN m.created_at END) OVER w AS last_in, "
                + "MAX(CASE WHEN m.direction = 'OUTBOUND' AND m.campaign_id IS NULL THEN m.created_at END) OVER w AS last_out, "
                + "ROW_NUMBER() OVER (PARTITION BY m.conversation_id ORDER BY m.created_at DESC, m.id DESC) AS rn_any, "
                + "ROW_NUMBER() OVER (PARTITION BY m.conversation_id "
                + "ORDER BY (m.campaign_id IS NULL) DESC, m.created_at DESC, m.id DESC) AS rn_live "
                + "FROM " + messages + " m "
                + "JOIN " + migConversation + " x ON x.conversation_id = m.conversation_id AND x.inserted = 0"
                + scope + " WINDOW w AS (PARTITION BY m.conversation_id)) ";

        // empty: fill from the newest message of any kind (as the live campaign send does);
        // otherwise only a newer non-campaign message than the one shown moves the block
        String fill = "cv.last_message_at IS NULL";
        String advance = "(nl.id IS NOT NULL AND nl.created_at > cv.last_message_at "
                + "AND (lm.id IS NULL OR nl.created_at > lm.created_at))";
        String li = "GREATEST(COALESCE(cv.last_inbound_at, na.last_in), COALESCE(na.last_in, cv.last_inbound_at))";
        String lo = "GREATEST(COALESCE(cv.last_outbound_at, na.last_out), COALESCE(na.last_out, cv.last_outbound_at))";
        String win = "GREATEST(COALESCE(cv.window_expires_at, na.last_in + INTERVAL 24 HOUR), "
                + "COALESCE(na.last_in + INTERVAL 24 HOUR, cv.window_expires_at))";

        StringBuilder d = new StringBuilder(newest).append("SELECT cv.id");
        for (String[] col : new String[][]{{"last_message_id", "id"}, {"last_message_direction", "direction"},
                {"last_message_preview", "preview"}, {"last_message_at", "created_at"}}) {
            d.append(", CASE WHEN ").append(fill).append(" THEN na.").append(col[1])
                    .append(" WHEN ").append(advance).append(" THEN nl.").append(col[1])
                    .append(" ELSE cv.").append(col[0]).append(" END AS ").append(col[0]);
        }
        d.append(", ").append(li).append(" AS last_inbound_at, ").append(lo).append(" AS last_outbound_at, ")
                .append(win).append(" AS window_expires_at, ")
                .append("(").append(fill).append(" OR ").append(advance)
                .append(" OR NOT (cv.last_inbound_at <=> ").append(li).append(") OR NOT (cv.last_outbound_at <=> ").append(lo)
                .append(") OR NOT (cv.window_expires_at <=> ").append(win).append(")) AS changed ")
                .append("FROM newest na ")
                .append("JOIN ").append(conversations).append(" cv ON cv.id = na.conversation_id ")
                .append("LEFT JOIN newest nl ON nl.conversation_id = na.conversation_id AND nl.rn_live = 1 AND nl.campaign_id IS NULL ")
                .append("LEFT JOIN ").append(messages).append(" lm ON lm.id = cv.last_message_id ")
                .append("WHERE na.rn_any = 1");

        // NO_MERGE: d reads the table being updated, which MySQL allows only from a materialized derived table
        return "UPDATE /*+ NO_MERGE(d) */ " + conversations + " c JOIN (" + d + ") d ON d.id = c.id "
                + "SET c.last_message_id = d.last_message_id, c.last_message_direction = d.last_message_direction, "
                + "c.last_message_preview = d.last_message_preview, c.last_message_at = d.last_message_at, "
                + "c.last_inbound_at = d.last_inbound_at, c.last_outbound_at = d.last_outbound_at, "
                + "c.window_expires_at = d.window_expires_at, c.updated_at = c.updated_at "
                + "WHERE d.changed = 1";
    }
}
