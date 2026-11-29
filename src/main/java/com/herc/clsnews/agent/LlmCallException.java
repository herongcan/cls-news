package com.herc.clsnews.agent;

public class LlmCallException extends RuntimeException {

    private final int tokensIn;
    private final int tokensOut;

    public LlmCallException(String message, int tokensIn, int tokensOut) {
        super(message);
        this.tokensIn = tokensIn;
        this.tokensOut = tokensOut;
    }

    public int tokensIn() {
        return tokensIn;
    }

    public int tokensOut() {
        return tokensOut;
    }
}
