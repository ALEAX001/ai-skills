package app.pora;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static app.pora.Models.*;

/** Directed service patterns, independent of Android and the network. */
class RouteIndex {
    private final Map<Integer, Stop> stops = new HashMap<>(24576);
    private final Map<Integer, Group> groups = new HashMap<>();
    final Set<String> lines = new HashSet<>();
    private int currentOrigin;
    private final Map<Integer, Connections> reachable = new HashMap<>();
    private final List<Group> origins = new ArrayList<>();
    private boolean originsSorted;

    private static final Pattern WORDS = Pattern.compile("[^а-яa-z0-9]+");
    static final Pattern PREPOSITION = Pattern.compile("^(?:(?:от|до|на|из|к|с|у|автобус|маршрут) )+");
    private static final Pattern METRO = Pattern.compile("^(?:станци[яию] метро|метро|м) ");
    private static final Pattern ENDING = Pattern.compile("([сц]к|н|в)(?:ой|ую)(?= |$)");
    private static final Pattern STREET = Pattern.compile("(?:^| )ул(?:иц[аыуюе])?(?= |$)");
    private static final Pattern LINE = Pattern.compile("[а-яa-z0-9-]{1,14}");

    static String lineKey(String s) {
        String key = s.trim().toLowerCase(Locale.ROOT);
        if (key.startsWith("з-") || key.startsWith("з ")) key = key.substring(2);
        return key.replace(" ", "")
                .replace('m', 'м').replace('c', 'с').replace('e', 'е')
                .replace('h', 'н').replace('t', 'т');
    }

    static boolean validLine(String s) {
        return LINE.matcher(s).matches();
    }

    private static String words(String label) {
        String s = WORDS.matcher(label.toLowerCase(Locale.ROOT).replace('\u0451', 'е')).replaceAll(" ").trim();
        s = STREET.matcher(s).replaceAll(" улица").trim();
        return ENDING.matcher(s).replaceAll("$1ая");
    }

    static final class Path {
        final String line;
        final int[] ids;
        Path(String line, int[] ids) { this.line = line; this.ids = ids; }
    }

    private static final class Group {
        final int id;
        final String name, key;
        final boolean metro;
        final List<Stop> points = new ArrayList<>();
        final List<Path> paths = new ArrayList<>();
        final Set<String> numbers = new TreeSet<>(LINE_ORDER);
        Group(int id, String label) {
            this.id = id;
            name = label.replace('\u0451', 'е').replace('\u0401', 'Е');
            String s = words(label);
            metro = s.startsWith("метро ");
            key = metro ? s.substring(6) : s;
        }
    }

    private static final class Connections {
        final Map<Integer, Set<String>> platforms = new TreeMap<>();
        final Set<String> numbers = new TreeSet<>(LINE_ORDER);
        void add(int origin, String line) {
            Set<String> allowed = platforms.get(origin);
            if (allowed == null) {
                allowed = new TreeSet<>(LINE_ORDER);
                platforms.put(origin, allowed);
            }
            allowed.add(line);
            numbers.add(line);
        }
    }

    private static final Comparator<String> LINE_ORDER = new Comparator<String>() {
        @Override public int compare(String a, String b) {
            if (a.length() != b.length()) return Integer.compare(a.length(), b.length());
            return a.compareTo(b);
        }
    };

    private static final Comparator<Group> NAME_ORDER = new Comparator<Group>() {
        @Override public int compare(Group a, Group b) {
            if (a.metro != b.metro) return a.metro ? -1 : 1;
            int key = a.key.compareTo(b.key);
            return key != 0 ? key : Integer.compare(a.id, b.id);
        }
    };

    void addStop(Stop s) {
        stops.put(s.id, s);
        Group g = groups.get(s.group);
        if (g == null) {
            g = new Group(s.group, s.name);
            groups.put(g.id, g);
        }
        g.points.add(s);
    }

    boolean empty() { return stops.isEmpty(); }

    boolean index(Path path) {
        if (path.ids.length < 2 || !validLine(path.line)) return false;
        Set<Integer> added = new HashSet<>();
        Stop last = null;
        // A terminal is a destination, not a boarding opportunity for the same path.
        for (int i = path.ids.length - 1; i >= 0; i--) {
            Stop stop = stops.get(path.ids[i]);
            if (stop == null) continue;
            if (last == null) { last = stop; continue; }
            if (last.group == stop.group || !added.add(stop.group)) continue;
            Group g = groups.get(stop.group);
            if (g.paths.isEmpty()) {
                origins.add(g);
                originsSorted = false;
            }
            g.paths.add(path);
            g.numbers.add(path.line);
            last = stop;
        }
        if (added.isEmpty()) return false;
        lines.add(path.line);
        reachable.clear();
        currentOrigin = 0;
        return true;
    }

    /** Match only a unique point within 2 metres. Labels alone cannot identify platforms. */
    int resolve(double lat, double lon) {
        int match = 0;
        for (Stop stop : stops.values()) {
            if (Math.abs(stop.lat - lat) > 0.00002 || Math.abs(stop.lon - lon) > 0.00004) continue;
            if (!(meters(stop, lat, lon) <= 2.0)) continue;
            if (match != 0) return 0;
            match = stop.id;
        }
        return match;
    }

    static double meters(Stop stop, double lat, double lon) {
        return 111195 * Math.hypot(lat - stop.lat, (lon - stop.lon) * Math.cos(Math.toRadians(lat)));
    }

    List<Stop> points(int group) {
        Group g = groups.get(group);
        return g == null ? Collections.<Stop>emptyList() : Collections.unmodifiableList(g.points);
    }

    private void connect(int from) {
        if (from == currentOrigin) return;
        reachable.clear();
        currentOrigin = from;
        Group origin = groups.get(from);
        if (origin == null) return;
        for (Path path : origin.paths) {
            List<Integer> boarding = new ArrayList<>();
            for (int id : path.ids) {
                Stop stop = stops.get(id);
                if (stop == null) continue;
                if (stop.group == from) {
                    boarding.add(id);
                } else if (!boarding.isEmpty()) {
                    Connections service = reachable.get(stop.group);
                    if (service == null) {
                        service = new Connections();
                        reachable.put(stop.group, service);
                    }
                    for (int board : boarding) service.add(board, path.line);
                }
            }
        }
    }

    public synchronized List<Trip> options(int fromGroup, int toGroup) {
        connect(fromGroup);
        List<Trip> result = new ArrayList<>();
        Connections service = reachable.get(toGroup);
        if (service == null) return result;
        Place to = place(groups.get(toGroup), service.numbers);
        for (Map.Entry<Integer, Set<String>> entry : service.platforms.entrySet()) {
            result.add(new Trip(stops.get(entry.getKey()), to, new ArrayList<>(entry.getValue())));
        }
        return result;
    }

    private static Place place(Group group, Set<String> numbers) {
        StringBuilder text = new StringBuilder();
        int count = 0;
        for (String line : numbers) {
            if (count == 4) { text.append("  +").append(numbers.size() - count); break; }
            if (count++ > 0) text.append(", ");
            text.append(line);
        }
        return new Place(group.id, group.name, text.toString());
    }

    private static boolean prefixWords(String key, String[] parts) {
        for (String part : parts) {
            if (!key.startsWith(part) && !key.contains(" " + part)) return false;
        }
        return true;
    }

    private static int score(Group g, String q, String[] parts, String number, Set<String> available) {
        if (q.isEmpty()) return 0;
        if (number != null && available.contains(number)) return 0;
        if (g.key.equals(q)) return 1;
        if (g.key.startsWith(q)) return 2;
        if (prefixWords(g.key, parts)) return 3;
        if (q.length() > 2 && g.key.contains(q)) return 4;
        return -1;
    }

    public List<Place> search(String query, int fromGroup, int limit) {
        return search(query, fromGroup, limit, null);
    }

    public synchronized List<Place> search(String query, int fromGroup, int limit, String selectedLine) {
        if (limit <= 0) return Collections.emptyList();
        if (fromGroup != 0) connect(fromGroup);
        if (fromGroup == 0 && !originsSorted) {
            Collections.sort(origins, NAME_ORDER);
            originsSorted = true;
        }
        String raw = PREPOSITION.matcher(words(query == null ? "" : query)).replaceFirst("");
        boolean metro = raw.equals("метро") || METRO.matcher(raw).find();
        String q = raw.equals("метро") ? "" : METRO.matcher(raw).replaceFirst("");
        String[] parts = q.split(" ");
        String line = lineKey(raw);
        boolean byNumber = !metro && lines.contains(line);
        boolean hasDigit = !metro && raw.matches("[а-яa-z]? ?[0-9]{1,5}[а-яa-z]?");
        String filter = selectedLine == null ? "" : lineKey(selectedLine);
        if (hasDigit && !byNumber) return Collections.emptyList();
        if (byNumber) {
            if (!filter.isEmpty() && !filter.equals(line)) return Collections.emptyList();
            filter = line;
        }
        List<List<Group>> ranked = new ArrayList<>(5);
        for (int i = 0; i < 5; i++) ranked.add(new ArrayList<Group>());
        Iterable<Group> candidates = fromGroup == 0 ? origins : destinationGroups();
        for (Group g : candidates) {
            if (metro && !g.metro) continue;
            Set<String> available = fromGroup == 0 ? g.numbers : reachable.get(g.id).numbers;
            if (!filter.isEmpty() && !available.contains(filter)) continue;
            int rank = score(g, q, parts, byNumber ? line : null, available);
            if (rank < 0) continue;
            if (ranked.get(rank).size() < limit) ranked.get(rank).add(g);
            if (ranked.get(0).size() >= limit) break;
        }
        List<Place> results = new ArrayList<>();
        for (List<Group> bucket : ranked) {
            for (Group g : bucket) {
                Set<String> show = !filter.isEmpty() ? Collections.singleton(filter) :
                        (fromGroup == 0 ? g.numbers : reachable.get(g.id).numbers);
                results.add(place(g, show));
                if (results.size() >= limit) return results;
            }
        }
        return results;
    }

    private List<Group> destinationGroups() {
        List<Group> result = new ArrayList<>(reachable.size());
        for (int group : reachable.keySet()) result.add(groups.get(group));
        Collections.sort(result, NAME_ORDER);
        return result;
    }
}
