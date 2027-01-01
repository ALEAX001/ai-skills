package app.pora;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import static app.pora.Models.*;

/** Selection and arrivals are read and changed only on the main looper. */
public final class Monitor {
    private Monitor() {}
    static final long PERIOD = 5 * 60_000L;
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static TripWindow trips;
    private static Board ordinary, temporary;

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("commute", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        return nm != null && nm.areNotificationsEnabled() && Alerts.channelAllowed(c)
                && (Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED);
    }

    static boolean awake(Context c) {
        return c.getSystemService(PowerManager.class).isInteractive();
    }

    private static Trip read(SharedPreferences preferences, String key) {
        String raw = preferences.getString(key, null);
        if (raw == null) return null;
        try {
            JSONObject t = new JSONObject(raw);
            Stop from = new Stop(t.getInt("point"), t.getString("from"), t.getDouble("lat"),
                    t.getDouble("lon"), t.getInt("origin"));
            Place to = new Place(t.getInt("target"), t.getString("to"), t.optString("details", ""));
            JSONArray arr = t.getJSONArray("lines");
            List<String> numbers = new ArrayList<>();
            for (int i=0; i<arr.length(); i++) numbers.add(arr.getString(i));
            if (!numbers.isEmpty()) return new Trip(from, to, numbers);
        } catch (JSONException invalid) {
            // Damage to one selection should not erase the other one.
        }
        preferences.edit().remove(key).apply();
        return null;
    }

    private static String encode(Trip next) {
        try {
            return new JSONObject().put("point", next.from.id).put("from", next.from.name)
                    .put("lat", next.from.lat).put("lon", next.from.lon).put("origin", next.from.group)
                    .put("target", next.to.group).put("to", next.to.name).put("details", next.to.hint)
                    .put("lines", new JSONArray(next.lines)).toString();
        } catch (JSONException badCoords) { throw new IllegalArgumentException(badCoords); }
    }

    private static TripWindow selection(Context c) {
        if (trips == null) {
            SharedPreferences p = prefs(c);
            trips = TripWindow.restore(read(p, "trip"), read(p, "once"), p.getLong("onceUntil", 0),
                    System.currentTimeMillis(), SystemClock.elapsedRealtime());
            if (trips.temporary == null && (p.contains("once") || p.contains("onceUntil"))) {
                p.edit().remove("once").remove("onceUntil").apply();
            }
        }
        if (trips.temporary != null && trips.remaining(SystemClock.elapsedRealtime()) == 0) {
            trips = new TripWindow(trips.saved);
            prefs(c).edit().remove("once").remove("onceUntil").apply();
            // The one-off board may still be visible in the activity.
            if (temporary != null) temporary.cancelBackground();
        }
        return trips;
    }

    static Trip saved(Context c) { return selection(c).saved; }
    static Trip active(Context c) { return selection(c).active(SystemClock.elapsedRealtime()); }

    static long onceUntil(Context c) {
        long left = selection(c).remaining(SystemClock.elapsedRealtime());
        return left == 0 ? 0 : System.currentTimeMillis() + left;
    }

    static void save(Context c, Trip next) {
        prefs(c).edit().putString("trip", encode(next)).remove("once").remove("onceUntil").apply();
        trips = new TripWindow(next);
        screenOff();
        ordinary = temporary = null;
    }

    static void once(Context c, Trip next) {
        trips = selection(c).once(next, SystemClock.elapsedRealtime());
        prefs(c).edit().putString("once", encode(next))
                .putLong("onceUntil", System.currentTimeMillis() + TripWindow.DURATION).apply();
        stopBackground();
        if (temporary != null) temporary.cancel();
        temporary = null;
    }

    /** Called from the visible activity after selection, permission changes and resume. */
    static void sync(Context c) {
        Intent service = new Intent(c, Alerts.class);
        if (active(c) == null || !enabled(c)) {
            stopBackground();
            c.stopService(service);
            c.getSystemService(NotificationManager.class).cancel(Alerts.ID);
        } else if (Alerts.running()) {
            Alerts.invalidate();
        } else {
            try {
                c.startForegroundService(service);
            } catch (IllegalStateException | SecurityException unable) {
                android.widget.Toast.makeText(c, "Не удалось показать уведомление", android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }

    /** Reuse one fetch when the activity and notification show the same trip. */
    static Board board(Context c, Trip target) {
        if (TripWindow.same(saved(c), target)) {
            if (ordinary == null) ordinary = new Board(target);
            return ordinary;
        }
        if (temporary == null || !TripWindow.same(temporary.target, target)) {
            if (temporary != null) temporary.cancel();
            temporary = new Board(target);
        }
        return temporary;
    }

    static void screenOff() {
        if (ordinary != null) ordinary.cancel();
        if (temporary != null) temporary.cancel();
    }

    static void stopBackground() {
        if (ordinary != null) ordinary.cancelBackground();
        if (temporary != null) temporary.cancelBackground();
    }

    static final class Board {
        private final Trip target;
        private Future<?> request;
        private boolean background;
        private int generation;
        private long attempt, success;
        private String issue;
        private List<Arrival> items = Collections.emptyList();

        private Board(Trip target) { this.target = target; }
        boolean busy() { return request != null; }
        List<Arrival> arrivals() { return items; }
        long updated() { return success; }
        String error() { return issue; }

        long untilRefresh() {
            long age = System.currentTimeMillis() - attempt;
            return age < 0 ? 0 : Math.max(0, PERIOD - age);
        }

        private void cancelBackground() {
            if (background) cancel();
        }

        private void cancel() {
            // The HTTP stack can still return a response after cancellation.
            if (request != null) {
                request.cancel(true);
                ++generation;
                request = null;
                attempt = success;
            }
        }

        void refresh(Context c, boolean force) {
            boolean service = c instanceof Alerts;
            if (!awake(c) || target == null) return;
            if (service && (!enabled(c) || !TripWindow.same(target, active(c)))) return;
            if (busy()) {
                // A shared fetch remains necessary while the activity is displaying it.
                if (!service) background = false;
                return;
            }
            if (!force && untilRefresh() > 0) return;
            Context app = c.getApplicationContext();
            background = service;
            attempt = System.currentTimeMillis();
            int token = ++generation;
            request = worker.submit(() -> {
                try {
                    List<Arrival> fresh = Moscow.fetch(app, target);
                    UI.post(() -> finish(app, token, fresh, null));
                } catch (IOException ex) {
                    UI.post(() -> finish(app, token, null, "Не удалось обновить табло. Проверьте соединение и маршрут."));
                } catch (RuntimeException invalid) {
                    UI.post(() -> finish(app, token, null, "Нет свежих данных. Попробуйте позже."));
                }
            });
        }

        private void finish(Context app, int token, List<Arrival> fresh, String reason) {
            if (token != generation) return;
            request = null;
            if (!awake(app)) { attempt = success; return; }
            if (background && (!enabled(app) || !TripWindow.same(target, active(app)))) {
                attempt = success;
                Alerts.invalidate();
                return;
            }
            issue = reason;
            if (reason == null) {
                items = Collections.unmodifiableList(new ArrayList<>(fresh));
                success = System.currentTimeMillis();
                attempt = success;
            } else {
                items = Collections.emptyList();
                success = 0;
            }
            Alerts.invalidate();
        }
    }
}
