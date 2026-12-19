package com.quotaflow.billing.service;

/**
 * Thrown when an upstream SSE channel aborts AFTER already streaming chunks to the client.
 * Prevents stream failover from splicing a second completion onto the same HTTP response stream,
 * while allowing billing to settle delivered partial tokens instead of issuing a full refund.
 */
public class MidStreamUpstreamAbortException extends RuntimeException {

    private final String channelName;
    private final int promptTokens;
    private final int partialCompletionTokens;
    private final int streamedChars;
    private final int chunksDelivered;

    public MidStreamUpstreamAbortException(
            String channelName,
            int promptTokens,
            int partialCompletionTokens,
            int streamedChars,
            int chunksDelivered,
            Throwable cause
    ) {
        super("Upstream channel '" + channelName + "' aborted mid-stream after delivering " + chunksDelivered + " chunk(s)", cause);
        this.channelName = channelName;
        this.promptTokens = promptTokens;
        this.partialCompletionTokens = partialCompletionTokens;
        this.streamedChars = streamedChars;
        this.chunksDelivered = chunksDelivered;
    }

    public String getChannelName() { return channelName; }
    public int getPromptTokens() { return promptTokens; }
    public int getPartialCompletionTokens() { return partialCompletionTokens; }
    public int getStreamedChars() { return streamedChars; }
    public int getChunksDelivered() { return chunksDelivered; }
}
