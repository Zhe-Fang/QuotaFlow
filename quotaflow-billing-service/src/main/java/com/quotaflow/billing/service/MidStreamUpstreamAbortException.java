package com.quotaflow.billing.service;

/**
 * Thrown when an upstream SSE channel aborts AFTER already streaming chunks to the client.
 * Prevents stream failover from splicing a second completion onto the same HTTP response stream,
 * while allowing billing to settle delivered partial tokens instead of issuing a full refund.
 */
public class MidStreamUpstreamAbortException extends PartialStreamException {

    public MidStreamUpstreamAbortException(
            String channelName,
            int promptTokens,
            int partialCompletionTokens,
            int streamedChars,
            int chunksDelivered,
            Throwable cause
    ) {
        super(
                "Upstream channel '" + channelName + "' aborted mid-stream after delivering " + chunksDelivered + " chunk(s)",
                channelName,
                promptTokens,
                partialCompletionTokens,
                streamedChars,
                chunksDelivered,
                cause
        );
    }
}
