package com.quotaflow.billing.service;

/**
 * Common base exception for SSE streams interrupted after partial tokens were delivered.
 * Allows billing settlement to record PARTIAL usage uniformly without duplicating catch blocks.
 */
public abstract class PartialStreamException extends RuntimeException {

    private final String channelName;
    private final int promptTokens;
    private final int partialCompletionTokens;
    private final int streamedChars;
    private final int chunksDelivered;

    protected PartialStreamException(
            String message,
            String channelName,
            int promptTokens,
            int partialCompletionTokens,
            int streamedChars,
            int chunksDelivered,
            Throwable cause
    ) {
        super(message, cause);
        this.channelName = channelName;
        this.promptTokens = promptTokens;
        this.partialCompletionTokens = partialCompletionTokens;
        this.streamedChars = streamedChars;
        this.chunksDelivered = chunksDelivered;
    }

    public String getChannelName() {
        return channelName;
    }

    public int getPromptTokens() {
        return promptTokens;
    }

    public int getPartialCompletionTokens() {
        return partialCompletionTokens;
    }

    public int getStreamedChars() {
        return streamedChars;
    }

    public int getChunksDelivered() {
        return chunksDelivered;
    }
}
