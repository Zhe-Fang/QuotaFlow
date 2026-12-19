package com.quotaflow.common.money;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Exact integer money math in micro-USD (1 USD = 1,000,000 microUSD).
 * Avoids floating-point rounding drift and works natively with Redis Lua integer math.
 */
public final class MicroUsd {

    public static final long ONE_USD = 1_000_000L;

    private MicroUsd() {
    }

    /**
     * Computes exact token cost using ceiling division so fractional micro-USD never rounds down to 0.
     */
    public static long costForTokens(
            int promptTokens,
            int completionTokens,
            long inputPricePer1kMicroUsd,
            long outputPricePer1kMicroUsd
    ) {
        if (promptTokens < 0 || completionTokens < 0) {
            throw new IllegalArgumentException("Token counts must be non-negative");
        }
        if (inputPricePer1kMicroUsd < 0 || outputPricePer1kMicroUsd < 0) {
            throw new IllegalArgumentException("Prices must be non-negative");
        }
        long inputCost = ceilDiv(Math.multiplyExact((long) promptTokens, inputPricePer1kMicroUsd), 1000L);
        long outputCost = ceilDiv(Math.multiplyExact((long) completionTokens, outputPricePer1kMicroUsd), 1000L);
        return Math.addExact(inputCost, outputCost);
    }

    /**
     * Conservative pre-deduction estimate before forwarding to upstream LLM.
     */
    public static long estimateReserveCost(
            int estimatedPromptTokens,
            int maxOutputTokens,
            long inputPricePer1kMicroUsd,
            long outputPricePer1kMicroUsd
    ) {
        long estimated = costForTokens(
                Math.max(1, estimatedPromptTokens),
                Math.max(1, maxOutputTokens),
                inputPricePer1kMicroUsd,
                outputPricePer1kMicroUsd
        );
        return Math.max(1L, estimated);
    }

    public static String formatUsd(long microUsd) {
        BigDecimal usd = BigDecimal.valueOf(microUsd)
                .divide(BigDecimal.valueOf(ONE_USD), 6, RoundingMode.HALF_UP);
        return "$" + usd.toPlainString();
    }

    private static long ceilDiv(long numerator, long denominator) {
        if (numerator == 0L) {
            return 0L;
        }
        long q = numerator / denominator;
        long r = numerator % denominator;
        return r == 0L ? q : Math.addExact(q, 1L);
    }
}
