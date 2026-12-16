package com.abhi.dsaledger.ai;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Who the model calls on this thread are for. A caller opens a scope around the work that may call the model
 * (one answer, one narrative); {@link ObservedLlmClient} adds each call's tokens to it, and closing it hands the
 * totals, per model, to whoever records them. Calls outside any scope (evaluation runs, tests) are not attributed.
 */
public final class LlmCallScope implements AutoCloseable {

    /** Totals for one model within the scope. */
    public static final class Tally {
        public int calls;
        public long input;
        public long output;
        public long cacheRead;
    }

    private static final ThreadLocal<LlmCallScope> CURRENT = new ThreadLocal<>();

    private final long userId;
    private final String purpose;
    private final Consumer<LlmCallScope> onClose;
    private final LlmCallScope outer;
    private final Map<String, Tally> byModel = new LinkedHashMap<>();

    private LlmCallScope(long userId, String purpose, Consumer<LlmCallScope> onClose) {
        this.userId = userId;
        this.purpose = purpose;
        this.onClose = onClose;
        this.outer = CURRENT.get();
    }

    public static LlmCallScope open(long userId, String purpose, Consumer<LlmCallScope> onClose) {
        LlmCallScope scope = new LlmCallScope(userId, purpose, onClose);
        CURRENT.set(scope);
        return scope;
    }

    static void record(String model, Chat.Usage usage) {
        LlmCallScope scope = CURRENT.get();
        if (scope != null) {
            Tally t = scope.byModel.computeIfAbsent(model, m -> new Tally());
            t.calls++;
            t.input += usage.input();
            t.output += usage.output();
            t.cacheRead += usage.cacheRead();
        }
    }

    public long userId() {
        return userId;
    }

    public String purpose() {
        return purpose;
    }

    public Map<String, Tally> byModel() {
        return byModel;
    }

    @Override
    public void close() {
        if (outer == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(outer);
        }
        if (!byModel.isEmpty()) {
            onClose.accept(this);
        }
    }
}
