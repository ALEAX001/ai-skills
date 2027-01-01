package app.pora;

import java.util.Arrays;
import static app.pora.Models.*;

/** Simulated elapsed-realtime and wall clocks. No emulator or delay required. */
public final class TripWindowTests {
    private static int checked;
    private static void verify(boolean ok, String failure) {
        if (!ok) throw new AssertionError(failure);
        checked++;
    }

    private static Trip trip(int point, int target, String... numbers) {
        return new Trip(new Stop(point, "Остановка", 55.8, 37.4, 117),
                new Place(target, "Метро", ""), Arrays.asList(numbers));
    }

    public static void main(String[] args) {
        Trip normal = trip(115, 117, "90", "458");
        Trip first = trip(218, 1464, "270");
        Trip second = trip(10555, 1464, "270");
        long start = 100_000L, minute = 60_000L, end = start + 30 * minute;
        TripWindow initial = new TripWindow(normal);
        verify(initial.active(start) == normal && initial.remaining(start) == 0, "Default route");
        TripWindow once = initial.once(first, start);
        verify(once.saved == normal && once.active(start) == first, "Keep ordinary route intact");
        verify(once.remaining(start) == 30 * minute, "Half-hour duration");
        verify(once.active(end - 1) == first && once.remaining(end - 1) == 1, "Last millisecond");
        verify(once.active(end) == normal && once.remaining(end) == 0, "Restore at 30 minutes");
        verify(once.active(end + 90 * minute) == normal, "Resume after sleep");
        verify(new TripWindow(null).once(first, start).active(end) == null, "No saved route");

        TripWindow replaced = once.once(second, start + minute);
        verify(replaced.active(end) == second && replaced.remaining(end) == minute, "Restart timer");
        verify(replaced.active(end + minute) == normal, "Replace once, preserve ordinary route");
        long wall = 1_800_000_000_000L, until = wall + 30 * minute;
        TripWindow restored = TripWindow.restore(normal, first, until, wall + 29 * minute, start);
        verify(restored.active(start) == first && restored.remaining(start) == minute,
                "Cold start retains only the remaining time");
        verify(restored.active(start + minute) == normal, "Restored trip expires on time");
        verify(TripWindow.restore(normal, first, until, until, start).temporary == null, "Expired on launch");
        verify(TripWindow.restore(normal, first, until, wall - minute, start).temporary == null,
                "Clock rollback must not extend a restored trip beyond 30 minutes");
        verify(TripWindow.restore(normal, null, until, wall, start).active(start) == normal,
                "Ignore missing one-off route");
        verify(TripWindow.same(normal, trip(115, 117, "90", "458")), "Share reconstructed trip");
        verify(!TripWindow.same(first, second), "Separate physical stops with the same label");
        verify(!TripWindow.same(normal, trip(115, 117, "90")), "Separate line filters");
        verify(!TripWindow.same(normal, trip(115, 116, "90", "458")), "Separate destinations");
        System.out.println("Pora: " + checked + " notification selection checks passed");
    }
}
