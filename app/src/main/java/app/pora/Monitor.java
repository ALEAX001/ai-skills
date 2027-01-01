package app.pora;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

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

/** UI and notification share a single, screen-aware fetch. State changes on the main looper. */
public final class Monitor {
    private Monitor() {}
    static final long PERIOD = 5 * 60_000L;
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static Future<?> request;
    private static int generation;
    private static long attempt, success;
    private static String issue;
    private static List<Arrival> items = Collections.emptyList();
    private static Trip trip;
    private static boolean loaded;

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("commute", Context.MODE_PRIVATE);
    }
    public static boolean enabled(Context c) { return prefs(c).getBoolean("notify", false); }
    public static boolean busy() { return request != null; }
    public static List<Arrival> arrivals(Context c) { return items; }
    public static long updated(Context c) { return success; }
    public static String error(Context c) { return issue; }
    static boolean awake(Context c) {
        return c.getSystemService(PowerManager.class).isInteractive();
    }

    public static Trip saved(Context c) {
        if (loaded) return trip;
        loaded = true;
        String raw = prefs(c).getString("trip", null);
        if (raw == null) return null;
        try {
            JSONObject t = new JSONObject(raw);
            Stop from = new Stop(t.getInt("point"), t.getString("from"), t.getDouble("lat"),
                    t.getDouble("lon"), t.getInt("origin"));
            Place to = new Place(t.getInt("target"), t.getString("to"), t.optString("details", ""));
            JSONArray arr = t.getJSONArray("lines");
            List<String> numbers = new ArrayList<>();
            for (int i=0;i<arr.length();i++) numbers.add(arr.getString(i));
            if (!numbers.isEmpty()) trip = new Trip(from, to, numbers);
        } catch (JSONException invalid) {
            prefs(c).edit().remove("trip").remove("notify").apply();
        }
        return trip;
    }

    public static void save(Context c, Trip next) {
        try {
            JSONObject t = new JSONObject().put("point", next.from.id).put("from", next.from.name)
                    .put("lat", next.from.lat).put("lon", next.from.lon).put("origin", next.from.group)
                    .put("target", next.to.group).put("to", next.to.name).put("details", next.to.hint)
                    .put("lines", new JSONArray(next.lines));
            prefs(c).edit().putString("trip", t.toString()).apply();
        } catch (JSONException badCoords) { throw new IllegalArgumentException(badCoords); }
        if (request != null) request.cancel(true);
        ++generation;
        request = null;
        attempt = success = 0;
        issue = null;
        items = Collections.emptyList();
        trip = next;
        loaded = true;
        if (enabled(c)) enable(c, true);
        Alerts.invalidate();
    }

    public static void enable(Context c, boolean value) {
        boolean on = value && saved(c)!=null && Alerts.channelAllowed(c) && c.getSystemService(NotificationManager.class)
                .areNotificationsEnabled();
        if (enabled(c)!=on) prefs(c).edit().putBoolean("notify",on).apply();
        Intent service = new Intent(c, Alerts.class);
        if (!on) {
            c.stopService(service);
            c.getSystemService(NotificationManager.class).cancel(Alerts.ID);
        } else if (!Alerts.running()) {
            try {
                c.startForegroundService(service);
            } catch (IllegalStateException | SecurityException unable) {
                prefs(c).edit().putBoolean("notify",false).apply();
                android.widget.Toast.makeText(c, "Не удалось включить уведомления", android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }

    static long untilRefresh() {
        long age=System.currentTimeMillis()-attempt;
        return age<0 ? 0 : Math.max(0,PERIOD-age);
    }
    static void screenOff() {
        // A request interrupted by screen-off may still finish in the HTTP stack. Never publish it.
        if (request!=null) {
            request.cancel(true);
            ++generation;
            request=null;
            attempt=success;
        }
    }
    public static void refresh(Context c, boolean force) {
        Context app=c.getApplicationContext();
        Trip target=saved(app);
        if(target==null || busy() || !awake(app) || (!force && untilRefresh()>0)) return;
        attempt=System.currentTimeMillis();
        int token=++generation;
        request=worker.submit(() -> {
            try {
                List<Arrival> fresh=Moscow.fetch(app,target);
                UI.post(() -> finish(app,token,fresh,null));
            } catch(IOException ex) {
                UI.post(() -> finish(app,token,null,"Не удалось обновить табло. Проверьте соединение и маршрут."));
            } catch(RuntimeException invalid) {
                UI.post(() -> finish(app,token,null,"Нет свежих данных. Попробуйте позже."));
            }
        });
    }
    private static void finish(Context app,int token,List<Arrival> fresh,String reason) {
        if(token!=generation) return;
        request=null;
        if(!awake(app)) {attempt=success;return;}
        issue=reason;
        if (reason==null) {
            items=Collections.unmodifiableList(new ArrayList<>(fresh));
            success=System.currentTimeMillis();
            attempt=success;
        } else {
            items=Collections.emptyList();
            success=0;
        }
        Alerts.invalidate();
    }
}
