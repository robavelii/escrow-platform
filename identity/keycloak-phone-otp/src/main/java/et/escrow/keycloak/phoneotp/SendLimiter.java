package et.escrow.keycloak.phoneotp;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How often one number may be sent a code, across every login attempt: at most {@code maxPerWindow} within
 * {@code window}, and never two within {@code minInterval}. SMS costs money and a flood of codes is harassment, so this
 * holds whoever asks. Kept in memory: per Keycloak node, and reset on restart.
 */
public final class SendLimiter {
    /** Why a send was refused, or that it may go. */
    public sealed interface Verdict {
        record Allowed() implements Verdict {}

        record TooSoon(long waitSeconds) implements Verdict {}

        record TooMany() implements Verdict {}
    }

    private final int maxPerWindow;
    private final Duration window;
    private final Duration minInterval;
    private final Clock clock;
    private final Map<String, Deque<Instant>> sent = new ConcurrentHashMap<>();

    public SendLimiter(int maxPerWindow, Duration window, Duration minInterval, Clock clock) {
        this.maxPerWindow = maxPerWindow;
        this.window = window;
        this.minInterval = minInterval;
        this.clock = clock;
    }

    /** Records a send to {@code number} when it is allowed; changes nothing when it is not. */
    public Verdict tryAcquire(String number) {
        Instant now = clock.instant();
        Verdict[] verdict = new Verdict[1];
        sent.compute(number, (key, times) -> {
            Deque<Instant> recent = times == null ? new ArrayDeque<>() : times;
            while (!recent.isEmpty() && !recent.peekFirst().isAfter(now.minus(window))) {
                recent.pollFirst();
            }
            Instant last = recent.peekLast();
            if (last != null && last.plus(minInterval).isAfter(now)) {
                long wait = Duration.between(now, last.plus(minInterval)).toSeconds() + 1;
                verdict[0] = new Verdict.TooSoon(wait);
            } else if (recent.size() >= maxPerWindow) {
                verdict[0] = new Verdict.TooMany();
            } else {
                recent.addLast(now);
                verdict[0] = new Verdict.Allowed();
            }
            return recent.isEmpty() ? null : recent;
        });
        return verdict[0];
    }

    /** Gives back the last send to {@code number}: the SMS did not go, so it must not count. */
    public void release(String number) {
        sent.computeIfPresent(number, (key, times) -> {
            times.pollLast();
            return times.isEmpty() ? null : times;
        });
    }
}
