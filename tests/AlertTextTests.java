package app.pora;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Locale;
import java.util.TimeZone;
import app.pora.Models.Arrival;

/** Network-free checks of the collapsed and expanded Android notification. */
public final class AlertTextTests {
    private static final long NOW = (20 * 60 + 20) * 60_000L;
    private static int checked;

    private static AlertText render(long now, Arrival... arrivals) {
        SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.ROOT);
        clock.setTimeZone(TimeZone.getTimeZone("UTC"));
        return new AlertText(Arrays.asList(arrivals), now, clock, "Нет ближайших рейсов");
    }

    private static void expect(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
        checked++;
    }

    public static void main(String[] args) {
        Arrival first = new Arrival("90", NOW + 180_000, 1);
        Arrival second = new Arrival("90", NOW + 720_000, 1);
        Arrival other = new Arrival("270", NOW + 420_000, 1);
        Arrival plan = new Arrival("458", NOW + 180_000, 0);
        Arrival later = new Arrival("801", NOW + 420_000, 0);
        Arrival unknown = new Arrival("90", NOW + 840_000, -1);
        expect("90 · через 3 и 12 мин", render(NOW, first, second).compact);
        expect("90 · 3 мин / 270 · 7 мин", render(NOW, first, other, second).compact);
        expect("90 · 3 мин / 801 · 20:27 по плану", render(NOW, first, later).compact);
        expect("458 · 20:23 по плану / 270 · 7 мин", render(NOW, plan, other).compact);
        expect("458 · 20:23 / 801 · 20:27 по плану", render(NOW, plan, later).compact);
        expect("90 · 20:34 по табло", render(NOW, unknown).compact);
        expect("90 · 3 мин", render(NOW, first).compact);
        expect("90 · 1 мин", render(first.etaMs - 60_000, first).compact);
        expect("90 · <1 мин", render(first.etaMs - 59_999, first).compact);
        expect("90 · <1 и 10 мин", render(first.etaMs - 1, first, second).compact);
        expect("270 · 4 мин / 90 · 9 мин", render(first.etaMs, first, other, second).compact);
        expect("Нет ближайших рейсов", render(first.etaMs + 1, first).compact);
        expect(Arrays.asList("Нет ближайших рейсов"), render(NOW).rows);

        Arrival live = new Arrival("90", NOW + 360_000, 1);
        AlertText example = render(NOW, plan, live, later, second, unknown, new Arrival("458", NOW + 1_020_000, 0));
        expect("458 · 20:23 по плану / 90 · 6 мин", example.compact);
        expect(Arrays.asList("458  20:23 · по расписанию", "90\u2007  20:26 · через 6 мин",
                "801  20:27 · по расписанию", "90\u2007  20:32 · через 12 мин",
                "90\u2007  20:34 · данные табло"), example.rows);
        expect("90  20:23 · меньше минуты", render(first.etaMs - 1, first).rows.get(0));
        System.out.println("Pora: " + checked + " notification text checks passed");
    }
}
