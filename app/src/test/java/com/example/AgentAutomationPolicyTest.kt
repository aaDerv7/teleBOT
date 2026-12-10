package com.example

import com.example.domain.model.AgentConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAutomationPolicyTest {

  @Test
  fun fullAutoDoesNotOverrideIndividualAgentChoices() {
    val config = AgentConfig(
      fullAutoModeEnabled = true,
      scoutAutoEnabled = false,
      analystAutoEnabled = true,
      sniperAutoEnabled = false,
      bankAutoEnabled = false
    )

    assertFalse(config.canDiscoverCandidates())
    assertFalse(config.canAuditCandidates())
    assertFalse(config.canOpenPosition())
    assertFalse(config.canAutoHarvest())
    assertFalse(config.canAutoCompound())
  }

  @Test
  fun analystOffBlocksFreshEntriesButDoesNotDisableSniperReentry() {
    val config = AgentConfig(
      analystAutoEnabled = false,
      sniperAutoEnabled = true
    )

    assertFalse(config.canAuditCandidates())
    assertFalse(config.canOpenPosition(isReentry = false))
    assertTrue(config.canOpenPosition(isReentry = true))
  }

  @Test
  fun bankOffDisablesHarvestAndCompoundingWithoutChangingRiskDefaults() {
    val config = AgentConfig(
      bankAutoEnabled = false,
      autoHarvestEnabled = true,
      autoCompoundEnabled = true
    )

    assertFalse(config.canAutoHarvest())
    assertFalse(config.canAutoCompound())
    assertTrue(config.riskAutoEnabled)
  }

  @Test
  fun selectedAgentsCanRunUnderFullAuto() {
    val config = AgentConfig(
      fullAutoModeEnabled = true,
      scoutAutoEnabled = true,
      analystAutoEnabled = true,
      sniperAutoEnabled = true,
      bankAutoEnabled = true
    )

    assertTrue(config.canDiscoverCandidates())
    assertTrue(config.canAuditCandidates())
    assertTrue(config.canOpenPosition())
    assertTrue(config.canAutoHarvest())
    assertTrue(config.canAutoCompound())
  }
}
