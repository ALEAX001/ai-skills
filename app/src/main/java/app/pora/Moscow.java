package app.pora;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static app.pora.Models.*;

/** Transport adapter. All entry points are blocking and must run off the UI thread. */
public final class Moscow {
    private Moscow() {}

    private static final String API = "https://api.moscowapp.mos.ru/v8.2/";
    private static final String BOARD = "https://moscowtransport.app/api/stop_v2/";
    private static final Pattern UUID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final long SCHEME_TTL = 6 * 60 * 60 * 1000L;
    private static final Map<String, Scheme> schemes = new LinkedHashMap<>();
    private static JSONObject seeds;

    private static boolean uuid(String value) {
        return value != null && UUID.matcher(value).matches()
                && !"00000000-0000-0000-0000-000000000000".equals(value);
    }

    private static JSONObject json(InputStream stream) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = stream.read(chunk)) != -1) {
            if (out.size() + n > 4 * 1024 * 1024) throw new IOException("Слишком большой ответ");
            out.write(chunk, 0, n);
        }
        try {
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("Не удалось прочитать ответ транспорта", e);
        }
    }

    private static JSONObject get(String address, boolean live) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Запрос прерван");
        HttpURLConnection conn = (HttpURLConnection) new URL(address).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(6500);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cache-Control", "no-cache");
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK)
                throw new IOException("Нет ответа от транспорта");
            try (InputStream input = conn.getInputStream()) {
                JSONObject result = json(input);
                if (live) {
                    long sent = conn.getDate();
                    if (conn.getHeaderFieldInt("Age", 0) > 0 ||
                            (sent > 0 && Math.abs(System.currentTimeMillis() - sent) > 60000))
                        throw new IOException("Табло вернуло устаревшие данные");
                }
                return result;
            }
        } finally {
            conn.disconnect();
        }
    }

    private static synchronized JSONObject bindings(Context context) {
        if (seeds == null) {
            try (InputStream stream = context.getAssets().open("bindings.json")) {
                seeds = json(stream);
            } catch (IOException absent) {
                seeds = new JSONObject();
            }
        }
        return seeds;
    }

    private static final class Node {
        final String id;
        final double lat, lon;

        Node(JSONObject raw) throws JSONException {
            id = raw.getString("id");
            lat = raw.getDouble("lat");
            lon = raw.getDouble("lon");
            if (!uuid(id) || !(lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180))
                throw new JSONException("Invalid stop coordinates or id");
        }

        boolean at(Stop s) { return Catalog.meters(s, lat, lon) <= 2.0; }
    }

    private static final class Path {
        final String id;
        final List<Node> nodes;

        Path(JSONObject raw) throws JSONException {
            id = raw.getString("id");
            if (!uuid(id)) throw new JSONException("Invalid service id");
            JSONArray stops = raw.getJSONArray("stops");
            TreeMap<Integer, Node> ordered = new TreeMap<>();
            for (int i = 0; i < stops.length(); i++) {
                JSONObject stop = stops.getJSONObject(i);
                if (ordered.put(stop.getInt("num"), new Node(stop)) != null)
                    throw new JSONException("Ambiguous stop sequence");
            }
            nodes = new ArrayList<>(ordered.values());
        }

        // A path ID alone cannot distinguish multiple visits to the same physical stop.
        // In that case all possible boarding occurrences must be before the destination.
        boolean passes(String board, List<Stop> targets) {
            boolean reached = false;
            for (int i = nodes.size() - 1; i >= 0; i--) {
                Node node = nodes.get(i);
                if (board.equals(node.id)) return reached;
                if (!reached) {
                    for (Stop stop : targets) {
                        if (node.at(stop)) { reached = true; break; }
                    }
                }
            }
            return false;
        }
    }

    private static final class Scheme {
        final long created = System.currentTimeMillis();
        final List<Path> paths = new ArrayList<>();

        Scheme(JSONObject raw, String routeId, String number) throws JSONException {
            if (!routeId.equals(raw.getString("id")) || !"bus".equals(raw.getString("type"))
                    || !number.equals(Catalog.lineKey(raw.getString("number"))))
                throw new JSONException("Unexpected route");
            JSONArray directions = raw.getJSONArray("directions");
            for (int i = 0; i < directions.length(); i++) {
                JSONArray variants = directions.getJSONObject(i).getJSONArray("routePaths");
                for (int j = 0; j < variants.length(); j++) paths.add(new Path(variants.getJSONObject(j)));
            }
            if (paths.isEmpty()) throw new JSONException("Empty route");
        }
    }

    private static Scheme scheme(String routeId, String number) throws IOException {
        if (!uuid(routeId)) throw new IOException("Нет кода маршрута");
        synchronized (schemes) {
            Scheme recent = schemes.get(routeId);
            if (recent != null && fresh(recent.created)) return recent;
        }
        try {
            Scheme loaded = new Scheme(get(API + "route_v3/" + routeId, false), routeId, number);
            synchronized (schemes) {
                if (schemes.size() >= 24) schemes.remove(schemes.keySet().iterator().next());
                schemes.put(routeId, loaded);
            }
            return loaded;
        } catch (JSONException invalid) {
            throw new IOException("Не удалось проверить схему маршрута", invalid);
        }
    }

    private static boolean fresh(long time) {
        long age = System.currentTimeMillis() - time;
        return age >= 0 && age < SCHEME_TTL;
    }

    private static List<String> routeIds(String number) throws IOException {
        List<String> routes = new ArrayList<>();
        if (!Catalog.validLine(number)) return routes;
        JSONObject found = get(API + "suggest?query=" + URLEncoder.encode(number, "UTF-8")
                + "&types=Route", false);
        JSONArray data = found.optJSONArray("data");
        if (data == null) throw new IOException("Сервис поиска временно недоступен");
        for (int i = 0; i < data.length(); i++) {
            JSONObject row = data.optJSONObject(i);
            if (row == null || (!"Автобус".equals(row.optString("name"))
                    && !"Электробус".equals(row.optString("name")))) continue;
            JSONObject route = row.optJSONObject("route");
            String id = row.optString("id");
            if (route != null && uuid(id) && number.equals(Catalog.lineKey(route.optString("number")))
                    && !routes.contains(id)) routes.add(id);
        }
        return routes;
    }

    static List<int[]> loadPaths(Catalog catalog, String line) throws IOException {
        List<int[]> paths = new ArrayList<>();
        for (String id : routeIds(line)) {
            for (Path path : scheme(id, line).paths) {
                int[] ids = new int[path.nodes.size()];
                for (int i = 0; i < ids.length; i++) {
                    Node stop = path.nodes.get(i);
                    ids[i] = catalog.resolve(stop.lat, stop.lon);
                }
                paths.add(ids);
            }
        }
        return paths;
    }

    private static String resolveBoard(Trip trip, List<Stop> targets) throws IOException {
        for (String raw : trip.lines) {
            String line = Catalog.lineKey(raw);
            Set<String> candidates = new HashSet<>();
            for (String routeId : routeIds(line)) {
                for (Path path : scheme(routeId, line).paths) {
                    for (Node node : path.nodes) {
                        if (node.at(trip.from) && path.passes(node.id, targets)) candidates.add(node.id);
                    }
                }
            }
            if (candidates.size() == 1) return candidates.iterator().next();
        }
        throw new IOException("Не удалось подтвердить место посадки");
    }

    private static Set<String> bundledDirections(JSONObject bindings, String line, Trip trip,
                                                  List<Stop> targets) {
        Set<String> verified = new HashSet<>();
        JSONArray known = bindings.optJSONArray("paths");
        if (known == null) return verified;
        for (int i = 0; i < known.length(); i++) {
            JSONArray p = known.optJSONArray(i);
            if (p == null || !line.equals(Catalog.lineKey(p.optString(0))) || !uuid(p.optString(1))) continue;
            JSONArray ids = p.optJSONArray(2);
            if (ids == null) continue;
            boolean reached = false;
            for (int j = ids.length() - 1; j >= 0; j--) {
                int code = ids.optInt(j);
                if (code == trip.from.id) {
                    if (reached) verified.add(p.optString(1));
                    break;
                }
                for (Stop stop : targets) if (stop.id == code) reached = true;
            }
        }
        return verified;
    }

    private static Set<String> confirmDirections(SharedPreferences local, Catalog catalog,
                                                 JSONObject bindings, Trip trip, String boardId,
                                                 JSONObject row, String line) throws IOException {
        String routeId = row.optString("id");
        List<Stop> targets = catalog.points(trip.to.group);
        Set<String> bundled = bundledDirections(bindings, line, trip, targets);
        JSONArray times = row.optJSONArray("externalForecast");
        if (!bundled.isEmpty() && times != null) {
            for (int i = 0; i < times.length(); i++) {
                JSONObject time = times.optJSONObject(i);
                if (time != null && bundled.contains(time.optString("routePathId"))) return bundled;
            }
        }
        String key = "route:" + boardId + ":" + routeId + ":" + trip.to.group;
        Set<String> verified = new HashSet<>();
        if (fresh(local.getLong(key + ":at", 0L))) {
            for (String id : local.getString(key, "").split(",")) if (uuid(id)) verified.add(id);
            if (!verified.isEmpty()) return verified;
        }
        for (Path path : scheme(routeId, line).paths) {
            if (path.passes(boardId, targets)) verified.add(path.id);
        }
        if (!verified.isEmpty()) {
            local.edit().putString(key, String.join(",", verified))
                    .putLong(key + ":at", System.currentTimeMillis()).apply();
        }
        return verified;
    }

    // The board uses seconds from the response, not from completion of later lookups.
    static Arrival arrival(String line, long at, Object rawSeconds, Object telemetry) {
        if (!(rawSeconds instanceof Number)) return null;
        double seconds = ((Number)rawSeconds).doubleValue();
        if (!(seconds >= 0 && seconds <= 86400)) return null;
        int kind = -1;
        if (telemetry instanceof Number) {
            double flag = ((Number)telemetry).doubleValue();
            if (flag == 1 || flag == 0) kind = (int)flag;
        }
        return new Arrival(line, at + Math.round(seconds * 1000), kind);
    }

    private static List<Arrival> readTimes(JSONObject route, Set<String> allowed,
                                           long at) throws IOException {
        List<Arrival> list = new ArrayList<>();
        JSONArray times = route.optJSONArray("externalForecast");
        if (times == null || times.length() == 0) return list;
        String line = Catalog.lineKey(route.optString("number"));
        for (int i = 0; i < times.length(); i++) {
            JSONObject row = times.optJSONObject(i);
            if (row == null || !allowed.contains(row.optString("routePathId"))) continue;
            Arrival event = arrival(line, at, row.opt("time"), row.opt("byTelemetry"));
            if (event != null) list.add(event);
        }
        if (list.isEmpty()) throw new IOException("Нет подтвержденных рейсов в выбранную сторону");
        return list;
    }

    public static List<Arrival> fetch(Context context, final Trip trip) throws IOException {
        if (trip == null || trip.lines.isEmpty()) throw new IOException("Выберите маршрут");
        final Context app = context.getApplicationContext();
        final Catalog catalog = Catalog.load(app);
        List<Stop> targets = catalog.points(trip.to.group);
        if (targets.isEmpty() || trip.from.group == trip.to.group)
            throw new IOException("Выберите остановки заново");
        final SharedPreferences local = app.getSharedPreferences("verified-v1-" + catalog.version(), Context.MODE_PRIVATE);
        final JSONObject assets = bindings(app);
        String code = String.valueOf(trip.from.id);
        String saved = local.getString(code, assets.optString(code, ""));
        final String boardId = uuid(saved) ? saved : resolveBoard(trip, targets);
        JSONObject board = get(BOARD + boardId, true);
        final long at = System.currentTimeMillis();
        JSONArray routes = board.optJSONArray("routePath");
        if (!boardId.equals(board.optString("id")) || !code.equals(board.optString("internal_id"))
                || !(Catalog.meters(trip.from, board.optDouble("lat"), board.optDouble("lon")) <= 2.0)
                || routes == null) {
            local.edit().putString(code, "").apply();
            throw new IOException("Данные остановки изменились. Проверьте место посадки");
        }
        if (!boardId.equals(local.getString(code, null))) local.edit().putString(code, boardId).apply();
        final Set<String> selected = new HashSet<>();
        for (String line : trip.lines) selected.add(Catalog.lineKey(line));
        List<Callable<List<Arrival>>> tasks = new ArrayList<>();
        boolean present = false;
        for (int i = 0; i < routes.length(); i++) {
            final JSONObject row = routes.optJSONObject(i);
            if (row == null || !"bus".equals(row.optString("type"))) continue;
            final String line = Catalog.lineKey(row.optString("number"));
            if (!selected.contains(line)) continue;
            present = true;
            JSONArray times = row.optJSONArray("externalForecast");
            if (times == null || times.length() == 0) continue;
            tasks.add(new Callable<List<Arrival>>() {
                @Override public List<Arrival> call() throws IOException {
                    Set<String> pathIds = confirmDirections(local, catalog, assets, trip, boardId, row, line);
                    return readTimes(row, pathIds, at);
                }
            });
        }
        if (!present) throw new IOException("На табло нет выбранного маршрута");
        if (tasks.isEmpty()) return Collections.emptyList();

        List<Arrival> arrivals = new ArrayList<>();
        if (tasks.size() == 1) {
            try {
                arrivals.addAll(tasks.get(0).call());
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("Не удалось получить прогноз", e);
            }
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(3, tasks.size()));
            try {
                List<Future<List<Arrival>>> jobs = pool.invokeAll(tasks, 14, TimeUnit.SECONDS);
                for (Future<List<Arrival>> job : jobs) {
                    if (job.isCancelled()) continue;
                    try {
                        arrivals.addAll(job.get());
                    } catch (ExecutionException unavailable) {
                        // Keep other lines only when their directions are confirmed.
                    }
                }
                if (arrivals.isEmpty()) throw new IOException("Не удалось подтвердить направление");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IOException("Запрос прерван", stopped);
            } finally {
                pool.shutdownNow();
            }
        }
        Collections.sort(arrivals, new Comparator<Arrival>() {
            @Override public int compare(Arrival a, Arrival b) {
                int eta = Long.compare(a.etaMs, b.etaMs);
                if (eta != 0) return eta;
                int line = a.line.compareTo(b.line);
                return line != 0 ? line : Integer.compare(b.telemetry, a.telemetry);
            }
        });
        for (int i = arrivals.size() - 1; i > 0; i--) {
            Arrival a = arrivals.get(i), b = arrivals.get(i - 1);
            if (a.etaMs == b.etaMs && a.line.equals(b.line)) arrivals.remove(i);
        }
        return arrivals;
    }
}
