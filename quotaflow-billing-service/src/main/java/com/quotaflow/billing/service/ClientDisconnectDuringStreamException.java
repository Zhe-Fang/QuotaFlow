package com.quotaflow.billing.service;

import java.io.IOException;

/**
 * Thrown when the downstream HTTP client closes the SSE connection mid-stream after
 * the upstream LLM has already processed the prompt and emitted partial tokens.
 * Prevents free-riding revenue loss by triggering partial settlement instead of full rollback,
 * and avoids falsely tripping the upstream channel circuit breaker.
 */
public class ClientDisconnectDuringStreamException extends PartialStreamException {

    public ClientDisconnectDuringStreamException(
            String channelName,
            int promptTokens,
            int partialCompletionTokens,
            int streamedChars,
            int chunksDelivered,
            IOException cause
    ) {
        super(
                "Client disconnected mid-stream on channel '" + channelName + "' after "
                        + chunksDelivered + " chunks (" + streamedChars + " chars)",
                channelName,
                promptTokens,
                partialCompletionTokens,
                streamedChars,
                chunksDelivered,
                cause
        );
    }
}
