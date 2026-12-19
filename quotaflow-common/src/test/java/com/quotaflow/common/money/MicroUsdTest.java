package com.quotaflow.common.money;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MicroUsdTest {

    @Test
    void computesExactTokenCostWithCeilingRounding() {
        // gpt-4o-mini: $0.15/1M input (150 microUSD/1K), $0.60/1M output (600 microUSD/1K)
        long exact = MicroUsd.costForTokens(1000, 500, 150L, 600L);
        assertEquals(450L, exact);

        // 1 prompt token at 150 microUSD/1K rounds up to 1 microUSD instead of truncating to 0
        long tiny = MicroUsd.costForTokens(1, 0, 150L, 600L);
        assertEquals(1L, tiny);
    }

    @Test
    void formatsMicroUsdAsPlainDollarString() {
        assertEquals("$1.500000", MicroUsd.formatUsd(1_500_000L));
        assertEquals("$0.000450", MicroUsd.formatUsd(450L));
    }

    @Test
    void rejectsNegativeTokensOrPrices() {
        assertThrows(IllegalArgumentException.class, () -> MicroUsd.costForTokens(-1, 10, 150L, 600L));
        assertThrows(IllegalArgumentException.class, () -> MicroUsd.costForTokens(10, 10, -1L, 600L));
    }
}
