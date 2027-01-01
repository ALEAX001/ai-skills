package app.pora;

import static app.pora.Models.Trip;

/** One notification target. Elapsed time includes sleep and is immune to wall-clock edits. */
final class TripWindow {
    static final long DURATION = 30 * 60_000L;
    final Trip saved, temporary;
    private final long deadline;

    TripWindow(Trip saved) {
        this(saved, null, 0);
    }

    private TripWindow(Trip saved, Trip temporary, long deadline) {
        this.saved = saved;
        this.temporary = temporary;
        this.deadline = deadline;
    }

    TripWindow once(Trip choice, long elapsed) {
        return new TripWindow(saved, choice, elapsed + DURATION);
    }

    // A cold start must not give an old trip another full 30 minutes.
    static TripWindow restore(Trip saved, Trip temporary, long until, long now, long elapsed) {
        long left = until - now;
        if (temporary == null || left <= 0 || left > DURATION) return new TripWindow(saved);
        return new TripWindow(saved, temporary, elapsed + left);
    }

    long remaining(long elapsed) {
        return temporary == null ? 0 : Math.max(0, deadline - elapsed);
    }

    Trip active(long elapsed) {
        return remaining(elapsed) > 0 ? temporary : saved;
    }

    // The activity can reconstruct its own copy of a trip after rotation.
    static boolean same(Trip a, Trip b) {
        return a == b || (a != null && b != null && a.from.id == b.from.id
                && a.to.group == b.to.group && a.lines.equals(b.lines));
    }
}
