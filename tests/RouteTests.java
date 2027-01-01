package app.pora;

import java.util.Arrays;
import java.util.List;
import static app.pora.Models.*;

/** Network-free regression tests. IDs and sequence fragments come from the Moscow catalog. */
public final class RouteTests {
    private static int checked;
    private static void verify(boolean ok, String failure) {
        if (!ok) throw new AssertionError(failure);
        checked++;
    }

    private static void route(RouteIndex index, String line, int... points) {
        verify(index.index(new RouteIndex.Path(line, points)), "Invalid pattern " + line);
    }

    public static void main(String[] args) {
        RouteIndex index = new RouteIndex();
        index.addStop(new Stop(117, "Метро «Беломорская»", 55.86531154, 37.47707357, 117));
        index.addStop(new Stop(10555, "Метро «Беломорская»", 55.86569338, 37.47699980, 117));
        index.addStop(new Stop(218, "Метро «Беломорская»", 55.86691808, 37.47572273, 117));
        index.addStop(new Stop(211, "Метро «Беломорская»", 55.86632944, 37.47593628, 117));
        index.addStop(new Stop(8556, "Метро «Войковская»", 55.82065093, 37.49978348, 869));
        index.addStop(new Stop(952, "Метро «Войковская»", 55.821, 37.499, 869));
        index.addStop(new Stop(13452, "Метро «Речной вокзал»", 55.85458917, 37.47674339, 956));
        index.addStop(new Stop(961, "Метро «Речной вокзал»", 55.8543, 37.475, 956));
        index.addStop(new Stop(10300, "Метро «Речной вокзал»", 55.85471, 37.476665, 956));
        index.addStop(new Stop(1464, "Метро «Ховрино»", 55.88, 37.48, 1464));
        index.addStop(new Stop(1002838, "Метро «Ховрино»", 55.879, 37.481, 1464));
        index.addStop(new Stop(115, "Петрозаводская ул.", 55.86711, 37.49048, 115));
        route(index, "90", 8556, 115, 117, 961);
        route(index, "90", 13452, 10555, 952);
        route(index, "270", 10300, 10555, 218, 1002838);
        route(index, "270", 1464, 211, 117, 961);

        verify(index.points(117).size() == 4, "Physical points must be preserved");
        verify(index.search("до Беломорской", 0, 20).size() == 1, "Group repeated labels");
        verify(index.search("на метро Беломорская", 0, 20).get(0).group == 117, "Metro alias");
        verify(index.search("м. Беломорская", 0, 20).get(0).group == 117, "Metro prefix");
        verify(index.search("Петрозаводская улица", 0, 20).get(0).group == 115, "Street alias");
        verify(index.search("Ховрино", 117, 10, "90").isEmpty(), "90 must not serve Khovrino");
        verify(index.search("Ховрино", 117, 10, "270").get(0).hint.equals("270"), "Line filter");
        verify(index.search("автобус 90", 0, 20).size() == 4, "Search by number");
        verify(index.search("902", 0, 20).isEmpty(), "Exact number");
        verify(index.search("", 117, 2).size() == 2, "Respect result limit");
        verify(index.options(117, 117).isEmpty(), "No self journey");
        verify(index.options(117, 115).isEmpty(), "No journey against direction");
        List<Trip> toKhovrino = index.options(117, 1464);
        verify(toKhovrino.size() == 2, "270 has two options in one direction");
        verify(toKhovrino.get(0).from.id == 218 && toKhovrino.get(1).from.id == 10555,
                "Sort by platform, never by ETA");
        verify(toKhovrino.get(0).lines.equals(Arrays.asList("270")), "No 90 to Khovrino");
        verify(index.options(117, 869).get(0).from.id == 10555, "Correct side to Voykovskaya");
        verify(index.options(117, 956).get(0).lines.equals(Arrays.asList("90", "270")),
                "Group lines by platform");
        verify(index.options(869, 956).get(0).from.id == 8556, "Forward departure");
        verify(index.options(956, 869).get(0).from.id == 13452, "Return departure");
        verify(index.resolve(55.865692, 37.477) == 10555, "UUID candidate by coordinates");
        verify(index.resolve(Double.NaN, 37.477) == 0, "Invalid coordinates");
        verify(index.resolve(55.9, 37.4) == 0, "No arbitrary nearest point");
        verify(RouteIndex.lineKey("З-21").equals("21"), "Zelenograd prefix");
        verify(!RouteIndex.lineKey("М90").equals("90"), "Do not conflate distinct routes");
        verify(RouteIndex.lineKey("M3").equals("м3"), "Latin route prefix");
        Arrival live = Moscow.arrival("90", 100000L, 345, 1);
        verify(live.etaMs == 445000L && live.telemetry == 1, "ETA milliseconds");
        verify(Moscow.arrival("90", 0, 10, 0).telemetry == 0, "Schedule");
        verify(Moscow.arrival("90", 0, 12, null).telemetry == -1, "Unknown source");
        verify(Moscow.arrival("90", 0, -2, 1) == null, "Reject negative ETA");
        verify(Moscow.arrival("90", 0, Double.NaN, 1) == null, "Reject NaN");
        verify(Moscow.arrival("90", 0, 86401, 1) == null, "Reject out-of-range ETA");
        System.out.println("Pora: " + checked + " route and forecast checks passed");
    }
}
