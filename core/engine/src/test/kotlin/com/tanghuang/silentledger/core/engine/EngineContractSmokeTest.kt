package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EngineContractSmokeTest {
    @Test
    fun `currency default fx rates are strictly positive`() {
        CurrencyCode.entries.forEach { currency ->
            assertEquals(true, currency.defaultRateToCnyMicros > 0L)
        }
    }
}
