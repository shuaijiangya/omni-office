package cn.bugstack.agent;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Stateless, bounded plan / act / observe loop. A planner may choose only registered tools.
 * Each invocation owns a separate work context. Durable writes remain the host's responsibility.
 */
public final class AgentEngine<S> {
    public enum Access { READ, DRAFT }
    public enum Phase { STARTED, SUCCEEDED, REJECTED, FAILED }

    @FunctionalInterface public interface Planner<S> {
        /** Select a tool by name, or return null after the objective is satisfied. */
        String next(S state, List<Event> observations) throws Exception;
    }
    @FunctionalInterface public interface Dispatcher {
        String invoke(String name, java.util.concurrent.Callable<String> action) throws Exception;
    }
    @FunctionalInterface public interface Tool<S> {
        /** Return a public observation, never private inputs or model reasoning. */
        String execute(S state, Budget budget) throws Exception;
    }
    public static final class Retryable extends Exception {
        public Retryable(String publicFeedback) { super(publicFeedback); }
    }
    public static final class LimitReached extends IllegalStateException {
        private LimitReached(String cause) { super(cause); }
    }
    public static final class Limits {
        private final int steps;
        private final Duration duration;
        private final Access access;
        public Limits(int steps, Duration duration, Access access) {
            if (steps < 1 || duration.isNegative() || duration.isZero()) throw new IllegalArgumentException("Invalid budget");
            this.steps = steps;
            this.duration = duration;
            this.access = Objects.requireNonNull(access);
        }
    }
    /** Deadlines are cooperative. Blocking tools must pass remaining() to their transport. */
    public static final class Budget {
        private final LongSupplier clock;
        private final BooleanSupplier cancelled;
        private final long start, nanos;
        public static Budget forTurn(BooleanSupplier cancelled, Duration timeout) {
            return new Budget(System::nanoTime, cancelled, timeout);
        }
        private Budget(LongSupplier clock, BooleanSupplier cancelled, Duration timeout) {
            this.clock = clock;
            this.cancelled = cancelled;
            start = clock.getAsLong();
            nanos = timeout.toNanos();
        }
        public Duration remaining() {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException();
            long left = nanos - (clock.getAsLong() - start);
            if (left <= 0) throw new LimitReached("Deadline exceeded");
            return Duration.ofNanos(left);
        }
    }
    public static final class Event {
        private final int step;
        private final String tool;
        private final Phase phase;
        private final String summary;
        private final long elapsedMillis;
        private Event(int step, String tool, Phase phase, String summary, long nanos) {
            this.step = step;
            this.tool = tool;
            this.phase = phase;
            this.summary = Objects.requireNonNullElse(summary, "");
            this.elapsedMillis = nanos / 1_000_000;
        }
        public int step() { return step; }
        public String tool() { return tool; }
        public Phase phase() { return phase; }
        public String summary() { return summary; }
        public long elapsedMillis() { return elapsedMillis; }
    }
    private static final class Entry<S> {
        final Access access;
        final Tool<S> tool;
        Entry(Access access, Tool<S> tool) {
            this.access = Objects.requireNonNull(access);
            this.tool = Objects.requireNonNull(tool);
        }
    }
    public static final class Builder<S> {
        private final Map<String, Entry<S>> tools = new LinkedHashMap<>();
        private LongSupplier clock = System::nanoTime;
        private Builder() {}
        public Builder<S> clock(LongSupplier clock) { this.clock = Objects.requireNonNull(clock); return this; }
        public Builder<S> tool(String name, Access access, Tool<S> tool) {
            if (name.isBlank() || tools.putIfAbsent(name, new Entry<>(access, tool)) != null)
                throw new IllegalArgumentException("Empty or duplicate tool name");
            return this;
        }
        public AgentEngine<S> build() { return new AgentEngine<>(this); }
    }
    public static <S> Builder<S> builder() { return new Builder<>(); }
    private final Map<String, Entry<S>> tools;
    private final LongSupplier clock;
    private AgentEngine(Builder<S> builder) {
        tools = Map.copyOf(builder.tools);
        clock = builder.clock;
    }

    public List<Event> run(S state, Planner<S> planner, Limits limits, BooleanSupplier cancelled,
                           Consumer<Event> observer) throws Exception {
        return run(state, planner, limits, cancelled, observer, (name, action) -> action.call());
    }

    /** The dispatcher receives only the action already authorized for the current step. */
    public List<Event> run(S state, Planner<S> planner, Limits limits, BooleanSupplier cancelled,
                           Consumer<Event> observer, Dispatcher dispatcher) throws Exception {
        Budget budget = new Budget(clock, cancelled, limits.duration);
        List<Event> history = new ArrayList<>();
        for (int i = 1; ; i++) {
            budget.remaining();
            String name = planner.next(state, List.copyOf(history));
            budget.remaining();
            if (name == null) return List.copyOf(history);
            if (i > limits.steps) throw new LimitReached("Step limit exceeded");
            Entry<S> entry = tools.get(name);
            if (entry == null) throw new IllegalArgumentException("Unknown tool");
            if (entry.access == Access.DRAFT && limits.access == Access.READ)
                throw new SecurityException("Draft tool not permitted in read-only mode");
            long started = clock.getAsLong();
            observer.accept(new Event(i, name, Phase.STARTED, "", 0));
            Event observation;
            try {
                budget.remaining();
                String summary = dispatcher.invoke(name, () -> entry.tool.execute(state, budget));
                budget.remaining();
                observation = new Event(i, name, Phase.SUCCEEDED, summary, clock.getAsLong()-started);
            } catch (Retryable e) {
                observation = new Event(i, name, Phase.REJECTED, e.getMessage(), clock.getAsLong()-started);
            } catch (Exception e) {
                observer.accept(new Event(i, name, Phase.FAILED, "", clock.getAsLong()-started));
                throw e;
            }
            history.add(observation);
            observer.accept(observation);
        }
    }
}
