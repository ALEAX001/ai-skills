package app.pora;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.JsonReader;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.BufferedInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static app.pora.Models.*;

/** Immutable stops and an index of directed service patterns. One catalog per process. */
public final class Catalog extends RouteIndex {
    private static volatile Catalog instance;
    private final SharedPreferences extra;
    private String version = "";

    String version() { return version; }

    public static Catalog load(Context context) throws IOException {
        Catalog result = instance;
        if (result != null) return result;
        synchronized (Catalog.class) {
            if (instance == null) instance = new Catalog(context.getApplicationContext());
            return instance;
        }
    }

    // Older Android asset packagers strip gzip suffixes; inspect the content as well.
    private static InputStream open(Context context) throws IOException {
        InputStream asset;
        try {
            asset = context.getAssets().open("catalog.json.gz");
        } catch (FileNotFoundException stripped) {
            asset = context.getAssets().open("catalog.json");
        }
        BufferedInputStream stream = new BufferedInputStream(asset);
        try {
            stream.mark(2);
            int first = stream.read(), second = stream.read();
            stream.reset();
            if (first == 0x1f && second == 0x8b) return new GZIPInputStream(stream, 32768);
            return stream;
        } catch (IOException e) {
            stream.close();
            throw e;
        }
    }

    private Catalog(Context context) throws IOException {
        try (InputStream input = open(context);
             JsonReader reader = new JsonReader(new InputStreamReader(
                     input, StandardCharsets.UTF_8))) {
            List<Path> paths = new ArrayList<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if ("date".equals(key)) {
                    version = reader.nextString();
                } else if ("stops".equals(key)) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        reader.beginArray();
                        int id = reader.nextInt();
                        String name = reader.nextString().replace('\u0451', 'е').replace('\u0401', 'Е');
                        Stop s = new Stop(id, name, reader.nextDouble(), reader.nextDouble(), reader.nextInt());
                        reader.endArray();
                        addStop(s);
                    }
                    reader.endArray();
                } else if ("routes".equals(key)) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        reader.beginArray();
                        String line = lineKey(reader.nextString());
                        reader.beginArray();
                        List<Integer> ids = new ArrayList<>();
                        while (reader.hasNext()) ids.add(reader.nextInt());
                        reader.endArray();
                        reader.endArray();
                        int[] route = new int[ids.size()];
                        for (int i = 0; i < route.length; i++) route[i] = ids.get(i);
                        paths.add(new Path(line, route));
                    }
                    reader.endArray();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
            if (empty()) throw new IOException("Справочник остановок пуст");
            for (Path p : paths) index(p);
        } catch (IllegalStateException | NumberFormatException badData) {
            throw new IOException("Не удалось прочитать справочник остановок", badData);
        }
        extra = context.getSharedPreferences("extra-lines-v1-" + version, Context.MODE_PRIVATE);
        for (Map.Entry<String, ?> entry : extra.getAll().entrySet()) {
            String number = entry.getKey();
            if (!validLine(number) || lines.contains(number)) continue;
            try {
                JSONArray saved = new JSONArray(String.valueOf(entry.getValue()));
                for (int i = 0; i < saved.length(); i++) {
                    JSONArray arr = saved.getJSONArray(i);
                    int[] ids = new int[arr.length()];
                    for (int j = 0; j < ids.length; j++) ids[j] = arr.getInt(j);
                    index(new Path(number, ids));
                }
            } catch (JSONException invalid) {
                extra.edit().remove(number).apply();
            }
        }
    }

    // Lazy imports use a live route sequence, never the order of the search results.
    // No lock is held during the network call. The UI can keep searching offline.
    public boolean addLine(String line) throws IOException {
        String number = lineKey(PREPOSITION.matcher(line.trim().toLowerCase(Locale.ROOT)).replaceFirst(""));
        if (!validLine(number)) return false;
        synchronized (this) { if (lines.contains(number)) return true; }
        List<int[]> live = Moscow.loadPaths(this, number);
        synchronized (this) {
            if (lines.contains(number)) return true;
            JSONArray save = new JSONArray();
            for (int[] ids : live) {
                if (!index(new Path(number, ids))) continue;
                JSONArray arr = new JSONArray();
                for (int id : ids) arr.put(id);
                save.put(arr);
            }
            if (save.length() == 0) return false;
            extra.edit().putString(number, save.toString()).apply();
            return true;
        }
    }

}
