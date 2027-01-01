package app.pora;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** A physical stop is different from the group a passenger searches for. */
public final class Models {
    private Models() {}

    public static final class Stop {
        public final int id, group;
        public final String name;
        public final double lat, lon;
        public Stop(int id, String name, double lat, double lon, int group) {
            this.id=id; this.name=Objects.requireNonNull(name); this.lat=lat; this.lon=lon; this.group=group;
        }
    }

    public static final class Place {
        public final int group;
        public final String name, hint;
        public Place(int group, String name, String hint) {
            this.group=group; this.name=Objects.requireNonNull(name); this.hint=hint==null?"":hint;
        }
    }

    public static final class Trip {
        public final Stop from;
        public final Place to;
        public final List<String> lines;
        public Trip(Stop from, Place to, List<String> lines) {
            this.from=Objects.requireNonNull(from);
            this.to=Objects.requireNonNull(to);
            this.lines=Collections.unmodifiableList(new ArrayList<>(lines));
        }
    }

    /** telemetry is 1 for vehicle position, 0 for timetable and -1 for unspecified. */
    public static final class Arrival {
        public final String line;
        public final long etaMs;
        public final int telemetry;
        public Arrival(String line, long etaMs, int telemetry) {
            this.line=Objects.requireNonNull(line); this.etaMs=etaMs; this.telemetry=telemetry;
        }
    }
}
