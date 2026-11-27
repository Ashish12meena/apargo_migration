package com.aigreentick.migration.steps.messaging;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 09h: the WABA's onboarding_provider becomes broadcast_campaigns.credit_line (doc 70). */
class CampaignCreditLineTest {
    @Test
    void pinnacleAndMetaDirectMap() {
        assertEquals("PINNACLE", CampaignsStep.creditLine("PINNACLE"));
        assertEquals("META", CampaignsStep.creditLine("META_DIRECT"));
        assertEquals("META", CampaignsStep.creditLine(" META_DIRECT "));
    }

    @Test
    void anythingElseIsNull() {
        assertNull(CampaignsStep.creditLine(""));
        assertNull(CampaignsStep.creditLine(null));
        assertNull(CampaignsStep.creditLine("META"));
    }
}
