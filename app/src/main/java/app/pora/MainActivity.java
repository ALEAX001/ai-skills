package app.pora;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static app.pora.Models.*;
import static app.pora.Ui.*;

public final class MainActivity extends Activity {
    private static final int HOME = 0, FROM = 1, TO = 2, REVIEW = 3;
    private static final int PERMISSION_REQUEST = 14;
    private static final String POST = "android.permission.POST_NOTIFICATIONS";
    private static final long REFRESH_MS = Monitor.PERIOD;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService catalogWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.ROOT);
    private final Set<String> selected = new LinkedHashSet<>();
    private final String[] query = {"", "", ""};

    private Ui ui;
    private LinearLayout root, departures;
    private Catalog catalog;
    private boolean loading, resumed, expanded;
    private int page, sample, queryId;
    private Place from, to;
    private List<Trip> choices;
    private Future<?> pendingSearch;
    private TextView searchMessage;
    private LinearLayout fetchButton;
    private PlacesAdapter adapter;
    private String previousBoard;

    private Trip temporary;

    @Override protected void onCreate(Bundle state) {
        ui = new Ui(this);
        super.onCreate(state);
        clock.setTimeZone(TimeZone.getTimeZone("Europe/Moscow"));
        root = ui.install();
        if (state != null) restore(state);
        else if (Alerts.OPEN_BOARD.equals(getIntent().getAction())) selectNotificationTrip();
        if (page == HOME && trip() == null) page = FROM;
        if (page == HOME) showHome();
        else loadCatalog();
    }

    private Trip trip() { return temporary != null ? temporary : Monitor.saved(this); }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (Alerts.OPEN_BOARD.equals(intent.getAction())) {
            selectNotificationTrip();
            showHome();
        }
    }

    private void selectNotificationTrip() {
        Trip active = Monitor.active(this);
        temporary = active == Monitor.saved(this) ? null : active;
    }

    private void loadCatalog() {
        if (catalog != null) {
            if (page == REVIEW) review();
            else picker();
            return;
        }
        reset();
        ui.header(root, "", trip() != null ? this::onBackPressed : null);
        LinearLayout center = ui.col();
        center.setGravity(Gravity.CENTER);
        center.addView(new ProgressBar(this), ui.dp(32), ui.dp(32));
        ui.gap(center, 16);
        center.addView(ui.text("Открываем список остановок…", 16, ui.soft, false), WRAP, WRAP);
        ui.grow(root, center);
        if (loading) return;
        loading = true;
        catalogWorker.execute(() -> {
            try {
                Catalog ready = Catalog.load(getApplicationContext());
                main.post(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    catalog = ready;
                    loading = false;
                    if (page != HOME) loadCatalog();
                });
            } catch (IOException | RuntimeException e) {
                main.post(() -> {
                    loading = false;
                    if (isDestroyed() || isFinishing() || page == HOME) return;
                    center.removeAllViews();
                    ui.pad(center, 24, 0, 24, 0);
                    center.addView(ui.text("Не удалось открыть список остановок", 18, ui.ink, true));
                    ui.add(center, ui.button("Повторить", true, REFRESH, this::loadCatalog), 18);
                });
            }
        });
    }

    private void reset() {
        queryId++;
        if (pendingSearch != null) pendingSearch.cancel(false);
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(root.getWindowToken(), 0);
        root.removeAllViews();
        root.requestFocus();
        departures = null;
        previousBoard = null;
    }

    private void startSetup() {
        page = FROM;
        query[FROM] = query[TO] = "";
        from = to = null;
        choices = null;
        selected.clear();
        loadCatalog();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (page == REVIEW && catalog != null) {
            page = TO;
            picker();
        } else if (page == TO && catalog != null) {
            page = FROM;
            picker();
        } else if (page != HOME && trip() != null) {
            showHome();
        } else if (page == HOME && temporary != null) {
            temporary = null;
            if (trip() != null) showHome();
            else startSetup();
        } else {
            super.onBackPressed();
        }
    }

    private void picker() {
        reset();
        final boolean first = page == FROM;
        ui.header(root, "Шаг " + page + " из 3", first && trip() == null ? null : this::onBackPressed);
        LinearLayout top = ui.col();
        ui.pad(top, 20, 6, 20, 0);
        boolean hasSaved = Monitor.saved(this) != null;
        String title = first ? (hasSaved ? "Другая поездка" : "Обычный маршрут") : "Остановка назначения";
        TextView heading = ui.text(title, 25, ui.ink, true);
        ui.add(top, heading, 0);
        String subtitle = first ? (hasSaved ? "Выберите место посадки. Поездку можно не сохранять."
                : "Выберите, где обычно садитесь в автобус. Мы запомним ваш маршрут.")
                : (selectedLine() == null ? "Без пересадок" : "Автобус " + selectedLine())
                        + " от остановки «" + plain(from.name) + "».";
        TextView explanation = ui.text(subtitle, 15, ui.soft, false);
        ui.add(top, explanation, 8);
        View header = root.getChildAt(0);
        TextView credit = ui.text("Остановки Москвы  ·  data.mos.ru", 13, ui.blue, false);
        credit.setGravity(Gravity.CENTER);
        credit.setMinimumHeight(ui.dp(48));
        ui.tap(credit, ui.paper, 12, () -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://data.mos.ru/opendata/60662")));
            } catch (ActivityNotFoundException e) {
                Toast.makeText(this, "Не удалось открыть сайт", Toast.LENGTH_SHORT).show();
            }
        });
        // Keep the search and results reachable under large keyboards and in landscape.
        View.OnLayoutChangeListener compact = (v, l, t, r, b, ol, ot, or, ob) -> {
            int height = b - t;
            header.setVisibility(height < ui.dp(270) ? View.GONE : View.VISIBLE);
            heading.setVisibility(height < ui.dp(350) ? View.GONE : View.VISIBLE);
            explanation.setVisibility(height < ui.dp(400) ? View.GONE : View.VISIBLE);
            credit.setVisibility(height < ui.dp(480) ? View.GONE : View.VISIBLE);
        };
        root.addOnLayoutChangeListener(compact);
        top.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) { root.removeOnLayoutChangeListener(compact); }
        });

        LinearLayout box = ui.row();
        box.setBackground(ui.shape(ui.cloud, 16));
        ui.pad(box, 15, 2, 2, 2);
        ui.icon(box, SEARCH, ui.soft, 21);
        EditText search = new EditText(this);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);
        search.setBackground(null);
        search.setTextColor(ui.ink);
        search.setHintTextColor(ui.soft);
        search.setTextSize(16);
        ui.pad(search, 10, 8, 2, 8);
        search.setMinHeight(ui.dp(48));
        search.setHint(first ? "Остановка или автобус" : "Куда обычно едете?");
        search.setContentDescription(first ? "Остановка посадки или номер автобуса" : "Остановка назначения");
        search.setText(query[page]);
        search.setSelection(search.length());
        ui.grow(box, search);
        View clear = ui.smallButton(CLOSE, "Очистить поиск", () -> search.setText(""));
        box.addView(clear, ui.dp(48), ui.dp(48));
        clear.setVisibility(search.length() == 0 ? View.GONE : View.VISIBLE);
        ui.add(top, box, 17);
        ui.add(root, top, 0);
        ListView list = new ListView(this);
        list.setSelector(new ColorDrawable(ui.tint));
        list.setDivider(new ColorDrawable(ui.line));
        list.setDividerHeight(Math.max(1, ui.dp(1)));
        list.setFooterDividersEnabled(false);
        list.setVerticalScrollBarEnabled(false);
        ui.pad(list, 20, 0, 20, 16);
        list.setClipToPadding(false);

        LinearLayout footer = ui.col();
        ui.pad(footer, 0, 15, 0, 12);
        searchMessage = ui.text("Ищем остановки…", 15, ui.soft, false);
        ui.add(footer, searchMessage, 0);
        fetchButton = ui.button("Загрузить маршрут", true, 0, () -> addRoute(search));
        fetchButton.setVisibility(View.GONE);
        ui.add(footer, fetchButton, 14);
        list.addFooterView(footer, null, false);
        adapter = new PlacesAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= adapter.getCount()) return;
            Place picked = adapter.getItem(position);
            if (first) {
                from = picked;
                to = null;
                query[TO] = "";
                page = TO;
                picker();
            } else {
                to = picked;
                sample = 0;
                selected.clear();
                page = REVIEW;
                review();
            }
        });
        ui.grow(root, list);
        if (first) ui.add(root, credit, 0);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                query[page] = s.toString();
                clear.setVisibility(s.length() == 0 ? View.GONE : View.VISIBLE);
                searchPlaces(list);
            }
        });
        searchPlaces(list);
    }

    private void searchPlaces(ListView list) {
        final int request = ++queryId;
        if (pendingSearch != null) pendingSearch.cancel(false);
        final String term = query[page].trim();
        final int source = page == FROM ? 0 : from.group;
        final String line = source == 0 ? null : selectedLine();
        fetchButton.setVisibility(View.GONE);
        adapter.replace(Collections.emptyList());
        searchMessage.setText("Ищем остановки…");
        main.postDelayed(() -> {
            if (queryId != request) return;
            pendingSearch = catalogWorker.submit(() -> {
                List<Place> found = catalog.search(term, source, 80, line);
                main.post(() -> {
                    if (request != queryId || isDestroyed()) return;
                    adapter.replace(found);
                    list.setSelection(0);
                    if (found.isEmpty()) {
                        boolean canFetch = page == FROM && selectedLine() != null;
                        String tip = page == TO
                                ? "Среди загруженных маршрутов нет такого прямого рейса. Измените запрос или вернитесь к выбору посадки."
                                : canFetch ? "Маршрута «" + term + "» пока нет на телефоне. Загрузить его остановки из сети?"
                                : "Нет совпадений. Попробуйте ввести номер автобуса, чтобы добавить маршрут.";
                        searchMessage.setText(tip);
                        fetchButton.setVisibility(canFetch ? View.VISIBLE : View.GONE);
                    } else {
                        searchMessage.setText(found.size() >= 80 ? "Уточните название, чтобы сузить список." : "");
                    }
                });
            });
        }, term.isEmpty() ? 0 : 125);
    }

    private void addRoute(EditText search) {
        final String number = selectedLine();
        if (number == null) return;
        final int version = ++queryId;
        searchMessage.setText("Загружаем маршрут " + number + "…");
        fetchButton.setVisibility(View.GONE);
        network.execute(() -> {
            try {
                boolean added = catalog.addLine(number);
                main.post(() -> {
                    if (queryId != version || isDestroyed()) return;
                    if (added) {
                        picker();
                    } else {
                        searchMessage.setText("Не нашли автобус " + number + ". Проверьте номер.");
                        search.requestFocus();
                    }
                });
            } catch (IOException | RuntimeException e) {
                main.post(() -> {
                    if (queryId != version || isDestroyed()) return;
                    searchMessage.setText("Загрузить маршрут не удалось. Проверьте подключение к интернету.");
                    fetchButton.setVisibility(View.VISIBLE);
                });
            }
        });
    }

    private final class PlacesAdapter extends BaseAdapter {
        private List<Place> rows = Collections.emptyList();
        void replace(List<Place> values) { rows = values; notifyDataSetChanged(); }
        @Override public int getCount() { return rows.size(); }
        @Override public Place getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return getItem(i).group; }
        @Override public View getView(int i, View convert, ViewGroup parent) {
            if (convert == null) {
                LinearLayout line = ui.row();
                line.setMinimumHeight(ui.dp(68));
                ui.pad(line, 0, 12, 0, 12);
                ui.icon(line, PIN, ui.blue, 21);
                ui.gap(line, 12);
                LinearLayout labels = ui.col();
                TextView name = ui.text("", 16, ui.ink, true);
                TextView hint = ui.text("", 14, ui.soft, false);
                hint.setMaxLines(2);
                hint.setEllipsize(TextUtils.TruncateAt.END);
                ui.add(labels, name, 0);
                ui.add(labels, hint, 4);
                ui.grow(line, labels);
                ui.gap(line, 7);
                ui.icon(line, NEXT, ui.soft, 18);
                line.setTag(new TextView[]{name, hint});
                convert = line;
            }
            Place p = getItem(i);
            TextView[] labels = (TextView[]) convert.getTag();
            labels[0].setText(p.name);
            labels[1].setText(p.hint);
            labels[1].setVisibility(TextUtils.isEmpty(p.hint) ? View.GONE : View.VISIBLE);
            return convert;
        }
    }

    private String plain(String s) {
        return s.replace("«", "").replace("»", "").replace("\"", "");
    }

    private String selectedLine() {
        String s = query[FROM].trim().toLowerCase(Locale.ROOT)
                .replaceFirst("^(?:автобус|маршрут)\\s+", "");
        String line = Catalog.lineKey(s);
        return line.matches("[а-яa-z]{0,2}[0-9]{1,5}[а-яa-z]{0,2}") ? line : null;
    }

    private LinearLayout itinerary(String origin, String destination, Stop point) {
        LinearLayout row = ui.row();
        LinearLayout dots = ui.col();
        dots.setGravity(Gravity.CENTER_HORIZONTAL);
        View a = new View(this);
        a.setBackground(ui.shape(ui.blue, 6));
        dots.addView(a, ui.dp(9), ui.dp(9));
        View join = new View(this);
        join.setBackgroundColor(ui.blue);
        dots.addView(join, ui.dp(2), ui.dp(22));
        View b = new View(this);
        b.setBackground(ui.shape(ui.blue, 2));
        dots.addView(b, ui.dp(9), ui.dp(9));
        row.addView(dots, WRAP, WRAP);
        ui.gap(row, 13);
        LinearLayout names = ui.col();
        ui.add(names, ui.text(origin, 17, ui.ink, true), 0);
        ui.add(names, ui.text(destination, 17, ui.ink, true), 10);
        ui.grow(row, names);
        if (point != null) {
            row.addView(ui.smallButton(PIN, "Показать место посадки на карте", () -> map(point)),
                    ui.dp(48), ui.dp(48));
        }
        return row;
    }

    private void map(Stop stop) {
        String coordinates = stop.lat + "," + stop.lon;
        Uri uri = Uri.parse("geo:" + coordinates + "?z=18&q="
                + Uri.encode(coordinates + "(" + stop.name + ")"));
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException e) {
            try {
                Uri web = Uri.parse("https://yandex.ru/maps/?pt=" + stop.lon + "," + stop.lat + "&z=18");
                startActivity(new Intent(Intent.ACTION_VIEW, web));
            } catch (ActivityNotFoundException noMap) {
                Toast.makeText(this, "Не удалось открыть карту", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void review() {
        reset();
        choices = new ArrayList<>();
        String number = selectedLine();
        for (Trip option : catalog.options(from.group, to.group)) {
            if (number == null) choices.add(option);
            else if (option.lines.contains(number)) {
                choices.add(new Trip(option.from, option.to, Collections.singletonList(number)));
            }
        }
        if (choices.isEmpty()) {
            page = TO;
            picker();
            Toast.makeText(this, "Выберите другую остановку назначения", Toast.LENGTH_LONG).show();
            return;
        }
        if (sample >= choices.size()) sample = 0;
        Trip candidate = choices.get(sample);
        selected.retainAll(candidate.lines);
        if (selected.isEmpty()) selected.addAll(candidate.lines);
        ui.header(root, "Шаг 3 из 3", this::onBackPressed);
        LinearLayout body = ui.scroll(root);
        ui.add(body, ui.text("Ваша поездка", 26, ui.ink, true), 0);
        ui.add(body, itinerary(from.name, to.name, null), 18);

        final boolean multi = choices.size() > 1;
        if (multi) {
            ui.add(body, ui.text("Место посадки", 19, ui.ink, true), 24);
            ui.add(body, ui.text("Выберите удобную остановку. Метка справа откроет ее на карте.",
                    15, ui.soft, false), 6);
            for (int i = 0; i < choices.size(); i++) {
                final int index = i;
                Trip option = choices.get(i);
                boolean on = index == sample;
                LinearLayout line = ui.row();
                ui.pad(line, 14, 8, 2, 8);
                ui.tap(line, on ? ui.tint : ui.cloud, 15, () -> {
                    if (index == sample) return;
                    sample = index;
                    selected.clear();
                    review();
                });
                line.setSelected(on);
                LinearLayout label = ui.col();
                ui.add(label, ui.text("Остановка " + (index + 1), 16, on ? ui.blue : ui.ink, true), 0);
                ui.add(label, ui.text("Автобусы " + TextUtils.join(", ", option.lines), 14, ui.soft, false), 3);
                ui.grow(line, label);
                if (on) ui.icon(line, CHECK, ui.blue, 20);
                line.addView(ui.smallButton(PIN, "Остановка " + (index + 1) + " на карте",
                        () -> map(option.from)), ui.dp(48), ui.dp(48));
                ui.add(body, line, 9);
            }
        } else {
            ui.add(body, ui.button("Место посадки на карте", false, PIN, () -> map(candidate.from)), 19);
        }

        ui.add(body, ui.text(candidate.lines.size() == 1 ? "Прямой автобус" : "Подходящие автобусы",
                19, ui.ink, true), 24);
        LinearLayout lines = ui.col();
        ui.add(body, lines, 8);
        routeChoices(lines, candidate);
        // The scroll view gets the remaining height, including at large font scales.
        LinearLayout actions = ui.col();
        ui.pad(actions, 20, 8, 20, 6);
        ui.add(actions, ui.button("Сохранить маршрут", true, 0, () -> confirm(true)), 0);
        TextView once = ui.text("Только сейчас", 16, ui.blue, true);
        once.setGravity(Gravity.CENTER);
        once.setMinimumHeight(ui.dp(50));
        ui.tap(once, ui.paper, 15, () -> confirm(false));
        ui.add(actions, once, 2);
        ui.add(root, actions, 0);
    }

    private void routeChoices(LinearLayout lines, Trip candidate) {
        lines.removeAllViews();
        if (candidate.lines.size() == 1) {
            LinearLayout one = ui.row();
            one.addView(ui.badge(candidate.lines.get(0)));
            ui.add(lines, one, 4);
            return;
        }
        TextView caption = ui.text("Оставьте один или несколько номеров.", 15, ui.soft, false);
        ui.add(lines, caption, 0);
        for (String line : candidate.lines) {
            boolean on = selected.contains(line);
            LinearLayout item = ui.row();
            ui.pad(item, 12, 10, 14, 10);
            ui.tap(item, on ? ui.tint : ui.cloud, 14, () -> {
                if (selected.contains(line)) {
                    if (selected.size() == 1) {
                        Toast.makeText(this, "Выберите хотя бы один автобус", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    selected.remove(line);
                } else selected.add(line);
                routeChoices(lines, candidate);
            });
            item.setSelected(on);
            ui.grow(item, ui.text("Автобус " + line, 16, on ? ui.blue : ui.ink, true));
            item.setMinimumHeight(ui.dp(51));
            if (on) ui.icon(item, CHECK, ui.blue, 22);
            ui.add(lines, item, 7);
        }
    }

    private void confirm(boolean save) {
        Trip choice = choices.get(sample);
        List<String> numbers = new ArrayList<>(choice.lines);
        numbers.retainAll(selected);
        if (numbers.isEmpty()) return;
        Trip t = new Trip(choice.from, choice.to, numbers);
        boolean firstSave = save && Monitor.saved(this) == null;
        temporary = save ? null : t;
        if (save) Monitor.save(this, t);
        else Monitor.once(this, t);
        Monitor.board(this, t).refresh(this, true);
        showHome();
        if (firstSave && Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(POST) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{POST}, PERMISSION_REQUEST);
        } else {
            Monitor.sync(this);
        }
    }

    private void showHome() {
        Trip journey = trip();
        if (journey == null) { startSetup(); return; }
        reset();
        page = HOME;
        expanded = false;
        boolean once = temporary != null;
        ui.header(root, once ? "Разовая поездка" : "Обычный маршрут", once ? this::onBackPressed : null);
        LinearLayout body = ui.scroll(root);
        ui.add(body, itinerary(journey.from.name, journey.to.name, journey.from), 6);
        departures = ui.col();
        ui.add(body, departures, 20);
        drawArrivals();
        ui.add(body, ui.button("Обновить", true, REFRESH, () -> {
            Monitor.board(this, journey).refresh(this, true);
            drawArrivals();
        }), 16);

        if (once && Monitor.saved(this) != null) {
            ui.add(body, ui.button("К обычному маршруту", false, BACK, this::onBackPressed), 12);
            ui.gap(body, 4);
        }

        ui.add(body, ui.button("Другая поездка", false, EDIT, this::startSetup), once ? 10 : 0);
    }

    private String time(long stamp) { return clock.format(new Date(stamp)); }

    private String remaining(long eta, long now) {
        long left = eta - now;
        if (left < 60_000L) return "< 1 мин";
        return ((left + 59_999L) / 60_000L) + " мин";
    }

    private String source(Arrival a) {
        if (a.telemetry == 1) return "По прогнозу";
        if (a.telemetry == 0) return "По расписанию";
        return "Время по табло";
    }

    private void drawArrivals() {
        if (departures == null || page != HOME) return;
        long now = System.currentTimeMillis();
        Monitor.Board board = Monitor.board(this, trip());
        long stamp = board.updated();
        boolean busy = board.busy();
        String error = board.error();
        boolean expired = stamp > 0 && (now - stamp >= REFRESH_MS || stamp > now);
        List<Arrival> data = board.arrivals();
        List<Arrival> future = new ArrayList<>();
        StringBuilder key = new StringBuilder().append(stamp).append(expired).append(busy)
                .append(error).append(expanded);
        if (stamp > 0 && !expired && data != null) {
            for (Arrival a : data) {
                if (a.etaMs <= now) continue;
                future.add(a);
                key.append('|').append(a.line).append(a.etaMs).append(a.telemetry)
                        .append(remaining(a.etaMs, now));
            }
        }
        if (key.toString().equals(previousBoard)) return;
        previousBoard = key.toString();
        departures.removeAllViews();
        LinearLayout tile = ui.col();
        tile.setBackground(ui.shape(ui.tint, 23));
        ui.pad(tile, 19, 17, 19, 17);
        ui.add(departures, tile, 0);

        if (future.isEmpty()) {
            boolean waiting = busy || (stamp == 0 && TextUtils.isEmpty(error));
            String title = waiting ? "Обновляем…" : expired || !TextUtils.isEmpty(error)
                    ? "Нет свежих данных" : "Нет ближайших рейсов";
            ui.add(tile, ui.text(title, 24, ui.ink, true), 0);
            Trip current = trip();
            if (current != null) {
                String names = TextUtils.join(", ", current.lines);
                ui.add(tile, ui.text((current.lines.size() == 1 ? "Автобус " : "Автобусы ") + names,
                        16, ui.blue, true), 10);
            }
            if (!waiting && TextUtils.isEmpty(error)) {
                ui.add(tile, ui.text(expired ? "Обновите время прибытия."
                        : "Проверьте табло чуть позже.", 15, ui.soft, false), 8);
            }
        } else {
            Arrival a = future.get(0);
            LinearLayout first = ui.row();
            first.addView(ui.badge(a.line));
            ui.gap(first, 9);
            TextView detail = ui.text(source(a), 15, a.telemetry == 1 ? ui.green : ui.soft, true);
            detail.setGravity(Gravity.END);
            ui.grow(first, detail);
            ui.add(tile, first, 0);
            boolean live = a.telemetry == 1;
            TextView big = ui.text(live ? remaining(a.etaMs, now) : time(a.etaMs), 55, ui.blue, true);
            big.setMaxLines(1);
            big.setAutoSizeTextTypeUniformWithConfiguration(22, 56, 1, TypedValue.COMPLEX_UNIT_SP);
            ui.add(tile, big, 13);
            if (live) ui.add(tile, ui.text("Ожидается в " + time(a.etaMs), 16, ui.ink, false), 5);
        }
        String info = busy ? "Обновляем…" : stamp > 0 ? "Обновлено в " + time(stamp) : "";
        if (!info.isEmpty() && !(busy && future.isEmpty())) {
            ui.add(tile, ui.text(info, 13, ui.soft, false), 12);
        }
        if (!busy && !TextUtils.isEmpty(error)) {
            ui.add(tile, ui.text(error, 15, ui.amber, false), 10);
        }

        if (future.size() > 1) {
            ui.add(departures, ui.text("Следующие автобусы", 17, ui.ink, true), 21);
            int count = expanded ? future.size() : Math.min(future.size(), 4);
            for (int i = 1; i < count; i++) {
                Arrival a = future.get(i);
                LinearLayout row = ui.row();
                ui.pad(row, 0, 9, 0, 9);
                row.addView(ui.badge(a.line));
                ui.gap(row, 12);
                row.addView(ui.text(time(a.etaMs), 17, ui.ink, true));
                ui.gap(row, 12);
                ui.grow(row, ui.text(a.telemetry == 1 ? remaining(a.etaMs, now) : source(a),
                        15, a.telemetry == 1 ? ui.green : ui.soft, a.telemetry == 1));
                ui.add(departures, row, 0);
            }
            if (future.size() > 4) {
                TextView all = ui.text(expanded ? "Свернуть" : "Показать все прибытия", 15, ui.blue, true);
                all.setGravity(Gravity.CENTER);
                all.setMinimumHeight(ui.dp(48));
                ui.tap(all, ui.paper, 14, () -> { expanded = !expanded; drawArrivals(); });
                ui.add(departures, all, 0);
            }
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == PERMISSION_REQUEST && resumed) Monitor.sync(this);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            if (page == HOME) {
                Monitor.board(MainActivity.this, trip()).refresh(MainActivity.this, false);
                drawArrivals();
            }
            main.postDelayed(this, 1000);
        }
    };

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        Monitor.sync(this);
        main.removeCallbacks(tick);
        main.post(tick);
    }

    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(tick);
        super.onPause();
    }

    @Override protected void onDestroy() {
        queryId++;
        main.removeCallbacksAndMessages(null);
        catalogWorker.shutdownNow();
        network.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("page", page);
        out.putInt("platform", sample);
        out.putStringArray("queries", query);
        out.putStringArrayList("lines", new ArrayList<>(selected));
        if (from != null) putPlace(out, "from", from);
        if (to != null) putPlace(out, "to", to);
        if (temporary != null) {
            Stop s = temporary.from;
            out.putInt("stop", s.id);
            out.putInt("group", s.group);
            out.putString("name", s.name);
            out.putDouble("lat", s.lat);
            out.putDouble("lon", s.lon);
            putPlace(out, "destination", temporary.to);
            out.putStringArrayList("numbers", new ArrayList<>(temporary.lines));
        }
    }

    private void putPlace(Bundle b, String key, Place p) {
        b.putInt(key, p.group);
        b.putString(key + "Name", p.name);
    }

    private Place getPlace(Bundle b, String key) {
        return b.containsKey(key) ? new Place(b.getInt(key), b.getString(key + "Name"), "") : null;
    }

    private void restore(Bundle state) {
        page = state.getInt("page");
        sample = state.getInt("platform");
        String[] old = state.getStringArray("queries");
        if (old != null && old.length == query.length) System.arraycopy(old, 0, query, 0, query.length);
        List<String> lines = state.getStringArrayList("lines");
        if (lines != null) selected.addAll(lines);
        from = getPlace(state, "from");
        to = getPlace(state, "to");
        if (state.containsKey("stop")) {
            Stop s = new Stop(state.getInt("stop"), state.getString("name"), state.getDouble("lat"),
                    state.getDouble("lon"), state.getInt("group"));
            temporary = new Trip(s, getPlace(state, "destination"), state.getStringArrayList("numbers"));
        }
    }
}
