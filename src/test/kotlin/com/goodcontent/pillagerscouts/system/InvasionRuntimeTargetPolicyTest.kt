package com.goodcontent.pillagerscouts.system

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InvasionRuntimeTargetPolicyTest {
    @Test fun `live player in the mob level remains a valid pursuit target`() {
        assertTrue(CampaignTargetPolicy.mayPursue(CampaignTargetAvailability.LIVE_SAME_LEVEL))
    }

    @Test fun `dead target is suspended`() {
        assertFalse(CampaignTargetPolicy.mayPursue(CampaignTargetAvailability.DEAD))
    }

    @Test fun `absent logged out target is suspended`() {
        assertFalse(CampaignTargetPolicy.mayPursue(CampaignTargetAvailability.ABSENT))
    }

    @Test fun `live target in another dimension is suspended`() {
        assertFalse(CampaignTargetPolicy.mayPursue(CampaignTargetAvailability.DIFFERENT_LEVEL))
        assertFalse(CampaignTargetPolicy.mayPursue(CampaignTargetAvailability.INELIGIBLE_MODE))
    }

    @Test fun `scout declines an ally or unattackable entity even when alive in the same level`() {
        assertFalse(CampaignTargetPolicy.mayRetaliate(eligible = true, attackable = true, allied = true))
        assertFalse(CampaignTargetPolicy.mayRetaliate(eligible = true, attackable = false, allied = false))
        assertFalse(CampaignTargetPolicy.mayRetaliate(eligible = false, attackable = true, allied = false))
        assertTrue(CampaignTargetPolicy.mayRetaliate(eligible = true, attackable = true, allied = false))
    }

    @Test fun `scout retaliation lasts exactly two hundred ticks from the latest hit`() {
        assertTrue(CampaignTargetPolicy.recentHit(1_000, 1_000))
        assertTrue(CampaignTargetPolicy.recentHit(1_199, 1_000))
        assertFalse(CampaignTargetPolicy.recentHit(1_200, 1_000))
        assertFalse(CampaignTargetPolicy.recentHit(999, 1_000))
    }
}
