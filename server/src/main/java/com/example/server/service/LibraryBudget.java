package com.example.server.service;

/** One reservation per actual LLM request, shared by all workers of one library task. */
public final class LibraryBudget {
    private final int maxCalls;
    private final long maxTokens;
    private final double maxCost;
    private final int maxChars;
    private int calls;
    private int summaries;
    private long reserved;
    private double cost;

    public LibraryBudget(int maxCalls, long maxTokens, double maxCost, int maxChars) {
        this.maxCalls = maxCalls;
        this.maxTokens = maxTokens;
        this.maxCost = maxCost;
        this.maxChars = maxChars;
    }

    public synchronized void reserve(String prompt, int output, double inPrice, double outPrice) {
        long input = AgentTelemetry.estimateTokens(prompt) + 16;
        double price = (input * inPrice + output * outPrice) / 1_000_000d;
        if (output < 1 || prompt.length() > maxChars || calls >= maxCalls
                || reserved + input + output > maxTokens || (maxCost > 0 && cost + price > maxCost))
            throw new Exhausted();
        calls++;
        reserved += input + output;
        cost += price;
    }

    public synchronized int calls() { return calls; }
    // Preserve space for up to three maps, synthesis and verification on long uncached videos.
    public synchronized boolean allowSummary() {
        if (summaries >= 3 || maxCalls - calls <= 7 || reserved > maxTokens / 4) return false;
        summaries++;
        return true;
    }
    public synchronized long reserved() { return reserved; }

    public static class Exhausted extends IllegalStateException {
        public Exhausted() { super("知识库模型调用、上下文或费用预算不足，请减少选择或精简问题"); }
    }
}
