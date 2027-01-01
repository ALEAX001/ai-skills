package app.pora;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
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
import android.widget.Switch;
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
    private boolean loading, resumed, expanded, requestingPermission, changingSwitch;
    private int page, sample, queryId;
    private Place from, to;
    private List<Trip> choices;
    private Future<?> pendingSearch;
    private TextView searchMessage;
    private LinearLayout fetchButton;
    private PlacesAdapter adapter;
    private Switch notifications;
    private String previousBoard;

    // One-off journeys never enter the monitor's persistent preferences.
    private Trip temporary;
    private List<Arrival> tempArrivals = Collections.emptyList();
    private long tempUpdated, tempAttempt;
    private String tempError;
    private boolean tempLoading;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        clock.setTimeZone(TimeZone.getTimeZone("Europe/Moscow"));
        ui = new Ui(this);
        root = ui.install();
        if (state != null) restore(state);
        if (page == HOME && trip() == null) page = FROM;
        if (page == HOME) showHome();
        else loadCatalog();
    }

    private Trip trip() { return temporary != null ? temporary : Monitor.saved(this); }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Alerts opens the saved trip, even if a one-off board was previously on top.
        if (intent.getAction() == null && Monitor.saved(this) != null) {
            temporary = null;
            showHome();
        }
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
        center.addView(ui.text("Открываем список остановок…", 16, SOFT, false), WRAP, WRAP);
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
                    center.addView(ui.text("Не удалось открыть список остановок", 18, INK, true));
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
        notifications = null;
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
        TextView heading = ui.text(title, 25, INK, true);
        ui.add(top, heading, 0);
        String subtitle = first ? (hasSaved ? "Выберите место посадки. Поездку можно не сохранять."
                : "Выберите, где обычно садитесь в автобус. Мы запомним ваш маршрут.")
                : (selectedLine() == null ? "Без пересадок" : "Автобус " + selectedLine())
                        + " от остановки «" + plain(from.name) + "».";
        TextView explanation = ui.text(subtitle, 15, SOFT, false);
        ui.add(top, explanation, 8);
        View header = root.getChildAt(0);
        TextView credit = ui.text("Остановки Москвы  ·  data.mos.ru", 13, BLUE, false);
        credit.setGravity(Gravity.CENTER);
        credit.setMinimumHeight(ui.dp(48));
        ui.tap(credit, PAPER, 12, () -> {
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
        box.setBackground(ui.shape(CLOUD, 16));
        ui.pad(box, 15, 2, 2, 2);
        ui.icon(box, SEARCH, SOFT, 21);
        EditText search = new EditText(this);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);
        search.setBackground(null);
        search.setTextColor(INK);
        search.setHintTextColor(SOFT);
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
        list.setSelector(new ColorDrawable(TINT));
        list.setDivider(new ColorDrawable(LINE));
        list.setDividerHeight(Math.max(1, ui.dp(1)));
        list.setFooterDividersEnabled(false);
        list.setVerticalScrollBarEnabled(false);
        ui.pad(list, 20, 0, 20, 16);
        list.setClipToPadding(false);

        LinearLayout footer = ui.col();
        ui.pad(footer, 0, 15, 0, 12);
        searchMessage = ui.text("Ищем остановки…", 15, SOFT, false);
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
                ui.icon(line, PIN, BLUE, 21);
                ui.gap(line, 12);
                LinearLayout labels = ui.col();
                TextView name = ui.text("", 16, INK, true);
                TextView hint = ui.text("", 14, SOFT, false);
                hint.setMaxLines(2);
                hint.setEllipsize(TextUtils.TruncateAt.END);
                ui.add(labels, name, 0);
                ui.add(labels, hint, 4);
                ui.grow(line, labels);
                ui.gap(line, 7);
                ui.icon(line, NEXT, SOFT, 18);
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
        a.setBackground(ui.shape(BLUE, 6));
        dots.addView(a, ui.dp(9), ui.dp(9));
        View join = new View(this);
        join.setBackgroundColor(BLUE);
        dots.addView(join, ui.dp(2), ui.dp(22));
        View b = new View(this);
        b.setBackground(ui.shape(BLUE, 2));
        dots.addView(b, ui.dp(9), ui.dp(9));
        row.addView(dots, WRAP, WRAP);
        ui.gap(row, 13);
        LinearLayout names = ui.col();
        ui.add(names, ui.text(origin, 17, INK, true), 0);
        ui.add(names, ui.text(destination, 17, INK, true), 10);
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
        ui.add(body, ui.text("Ваша поездка", 26, INK, true), 0);
        ui.add(body, itinerary(from.name, to.name, null), 18);

        final boolean multi = choices.size() > 1;
        if (multi) {
            ui.add(body, ui.text("Место посадки", 19, INK, true), 24);
            ui.add(body, ui.text("Выберите удобную остановку. Метка справа откроет ее на карте.",
                    15, SOFT, false), 6);
            for (int i = 0; i < choices.size(); i++) {
                final int index = i;
                Trip option = choices.get(i);
                boolean on = index == sample;
                LinearLayout line = ui.row();
                ui.pad(line, 14, 8, 2, 8);
                ui.tap(line, on ? TINT : CLOUD, 15, () -> {
                    if (index == sample) return;
                    sample = index;
                    selected.clear();
                    review();
                });
                line.setSelected(on);
                LinearLayout label = ui.col();
                ui.add(label, ui.text("Остановка " + (index + 1), 16, on ? BLUE : INK, true), 0);
                ui.add(label, ui.text("Автобусы " + TextUtils.join(", ", option.lines), 14, SOFT, false), 3);
                ui.grow(line, label);
                if (on) ui.icon(line, CHECK, BLUE, 20);
                line.addView(ui.smallButton(PIN, "Остановка " + (index + 1) + " на карте",
                        () -> map(option.from)), ui.dp(48), ui.dp(48));
                ui.add(body, line, 9);
            }
        } else {
            ui.add(body, ui.button("Место посадки на карте", false, PIN, () -> map(candidate.from)), 19);
        }

        ui.add(body, ui.text(candidate.lines.size() == 1 ? "Прямой автобус" : "Подходящие автобусы",
                19, INK, true), 24);
        LinearLayout lines = ui.col();
        ui.add(body, lines, 8);
        routeChoices(lines, candidate);
        View save = ui.button("Сохранить маршрут", true, 0, () -> confirm(true));
        ui.add(body, save, 24);
        TextView once = ui.text("Только сейчас", 16, BLUE, true);
        once.setGravity(Gravity.CENTER);
        once.setMinimumHeight(ui.dp(50));
        ui.tap(once, PAPER, 15, () -> confirm(false));
        ui.add(body, once, 5);
    }

    private void routeChoices(LinearLayout lines, Trip candidate) {
        lines.removeAllViews();
        if (candidate.lines.size() == 1) {
            LinearLayout one = ui.row();
            one.addView(ui.badge(candidate.lines.get(0)));
            ui.add(lines, one, 4);
            return;
        }
        TextView caption = ui.text("Оставьте один или несколько номеров.", 15, SOFT, false);
        ui.add(lines, caption, 0);
        for (String line : candidate.lines) {
            boolean on = selected.contains(line);
            LinearLayout item = ui.row();
            ui.pad(item, 12, 10, 14, 10);
            ui.tap(item, on ? TINT : CLOUD, 14, () -> {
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
            ui.grow(item, ui.text("Автобус " + line, 16, on ? BLUE : INK, true));
            item.setMinimumHeight(ui.dp(51));
            if (on) ui.icon(item, CHECK, BLUE, 22);
            ui.add(lines, item, 7);
        }
    }

    private void confirm(boolean save) {
        Trip choice = choices.get(sample);
        List<String> numbers = new ArrayList<>(choice.lines);
        numbers.retainAll(selected);
        if (numbers.isEmpty()) return;
        Trip t = new Trip(choice.from, choice.to, numbers);
        if (save) {
            temporary = null;
            Monitor.save(this, t);
            Monitor.refresh(this, true);
        } else {
            temporary = t;
            tempArrivals = Collections.emptyList();
            tempAttempt = tempUpdated = 0;
            tempError = null;
            tempLoading = false;
        }
        showHome();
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
            if (temporary != null) fetchOnce();
            else Monitor.refresh(this, true);
            drawArrivals();
        }), 16);

        if (!once) {
            LinearLayout row = ui.row();
            ui.pad(row, 1, 10, 2, 0);
            ui.icon(row, ALERT, BLUE, 23);
            ui.gap(row, 10);
            ui.grow(row, ui.text("Уведомления", 17, INK, true));
            notifications = new Switch(this);
            notifications.setContentDescription("Уведомления");
            notifications.setMinimumHeight(ui.dp(48));
            notifications.setChecked(Monitor.enabled(this) && canNotify());
            int[][] states = new int[][]{{android.R.attr.state_checked}, {}};
            notifications.setThumbTintList(new ColorStateList(states, new int[]{BLUE, 0xFF687D94}));
            notifications.setTrackTintList(new ColorStateList(states, new int[]{0xFFB4CCFF, LINE}));
            notifications.setOnCheckedChangeListener((control, value) -> {
                if (!changingSwitch) toggleNotifications(value);
            });
            row.addView(notifications, WRAP, WRAP);
            ui.tap(row, PAPER, 16, () -> notifications.performClick());
            ui.add(body, row, 0);
            TextView note = ui.text("Если включить уведомления, маршрут будет виден на экране блокировки.",
                    14, SOFT, false);
            ui.pad(note, 1, 0, 2, 18);
            ui.add(body, note, 0);
        } else if (Monitor.saved(this) != null) {
            ui.add(body, ui.button("К обычному маршруту", false, BACK, this::onBackPressed), 12);
            ui.gap(body, 4);
        }

        ui.add(body, ui.button("Другая поездка", false, EDIT, this::startSetup), once ? 10 : 0);
        if (once && resumed) maybeRefreshOnce();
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
        boolean once = temporary != null;
        long stamp = once ? tempUpdated : Monitor.updated(this);
        boolean busy = once ? tempLoading : Monitor.busy();
        String error = once ? tempError : Monitor.error(this);
        boolean expired = stamp > 0 && (now - stamp >= REFRESH_MS || stamp > now);
        List<Arrival> data = once ? tempArrivals : Monitor.arrivals(this);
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
        tile.setBackground(ui.shape(TINT, 23));
        ui.pad(tile, 19, 17, 19, 17);
        ui.add(departures, tile, 0);

        if (future.isEmpty()) {
            boolean waiting = busy || (stamp == 0 && TextUtils.isEmpty(error));
            String title = waiting ? "Обновляем…" : expired || !TextUtils.isEmpty(error)
                    ? "Нет свежих данных" : "Нет ближайших рейсов";
            ui.add(tile, ui.text(title, 24, INK, true), 0);
            Trip current = trip();
            if (current != null) {
                String names = TextUtils.join(", ", current.lines);
                ui.add(tile, ui.text((current.lines.size() == 1 ? "Автобус " : "Автобусы ") + names,
                        16, BLUE, true), 10);
            }
            if (!waiting && TextUtils.isEmpty(error)) {
                ui.add(tile, ui.text(expired ? "Обновите время прибытия."
                        : "Проверьте табло чуть позже.", 15, SOFT, false), 8);
            }
        } else {
            Arrival a = future.get(0);
            LinearLayout first = ui.row();
            first.addView(ui.badge(a.line));
            ui.gap(first, 9);
            TextView detail = ui.text(source(a), 15, a.telemetry == 1 ? GREEN : SOFT, true);
            detail.setGravity(Gravity.END);
            ui.grow(first, detail);
            ui.add(tile, first, 0);
            boolean live = a.telemetry == 1;
            TextView big = ui.text(live ? remaining(a.etaMs, now) : time(a.etaMs), 55, BLUE, true);
            big.setMaxLines(1);
            big.setAutoSizeTextTypeUniformWithConfiguration(22, 56, 1, TypedValue.COMPLEX_UNIT_SP);
            ui.add(tile, big, 13);
            if (live) ui.add(tile, ui.text("Ожидается в " + time(a.etaMs), 16, INK, false), 5);
        }
        String info = busy ? "Обновляем…" : stamp > 0 ? "Обновлено в " + time(stamp) : "";
        if (!info.isEmpty() && !(busy && future.isEmpty())) {
            ui.add(tile, ui.text(info, 13, SOFT, false), 12);
        }
        if (!busy && !TextUtils.isEmpty(error)) {
            ui.add(tile, ui.text(error, 15, AMBER, false), 10);
        }

        if (future.size() > 1) {
            ui.add(departures, ui.text("Следующие автобусы", 17, INK, true), 21);
            int count = expanded ? future.size() : Math.min(future.size(), 4);
            for (int i = 1; i < count; i++) {
                Arrival a = future.get(i);
                LinearLayout row = ui.row();
                ui.pad(row, 0, 9, 0, 9);
                row.addView(ui.badge(a.line));
                ui.gap(row, 12);
                ui.grow(row, ui.text(a.telemetry == 1 ? remaining(a.etaMs, now) : source(a),
                        15, a.telemetry == 1 ? GREEN : SOFT, a.telemetry == 1));
                ui.gap(row, 5);
                row.addView(ui.text(time(a.etaMs), 17, INK, true));
                ui.add(departures, row, 0);
            }
            if (future.size() > 4) {
                TextView all = ui.text(expanded ? "Свернуть" : "Показать все прибытия", 15, BLUE, true);
                all.setGravity(Gravity.CENTER);
                all.setMinimumHeight(ui.dp(48));
                ui.tap(all, PAPER, 14, () -> { expanded = !expanded; drawArrivals(); });
                ui.add(departures, all, 0);
            }
        }
    }

    private boolean canNotify() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        return nm != null && nm.areNotificationsEnabled() && Alerts.channelAllowed(this)
                && (Build.VERSION.SDK_INT < 33 || checkSelfPermission(POST) == PackageManager.PERMISSION_GRANTED);
    }

    private void updateSwitch(boolean checked) {
        if (notifications == null || notifications.isChecked() == checked) return;
        changingSwitch = true;
        notifications.setChecked(checked);
        changingSwitch = false;
    }

    private void toggleNotifications(boolean on) {
        if (!on || canNotify()) {
            Monitor.enable(this, on);
            if (on) Monitor.refresh(this, false);
            updateSwitch(Monitor.enabled(this));
            return;
        }
        updateSwitch(false);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(POST) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{POST}, PERMISSION_REQUEST);
        } else offerSettings();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != PERMISSION_REQUEST) return;
        requestingPermission = false;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            if (!Alerts.channelAllowed(this)) { offerSettings(); return; }
            Monitor.enable(this, true);
            Monitor.refresh(this, false);
            updateSwitch(Monitor.enabled(this));
        } else if (results.length > 0 && !shouldShowRequestPermissionRationale(POST)) {
            offerSettings();
        } else Toast.makeText(this, "Время прибытия доступно в приложении", Toast.LENGTH_SHORT).show();
    }

    private void offerSettings() {
        new AlertDialog.Builder(this).setTitle("Уведомления отключены")
                .setMessage("Разрешите уведомления в настройках Android. Время прибытия можно смотреть и в приложении.")
                .setNegativeButton("Позже", null)
                .setPositiveButton("Открыть настройки", (dialog, button) -> {
                    try {
                        requestingPermission = true;
                        NotificationManager nm = getSystemService(NotificationManager.class);
                        boolean channel = nm != null && nm.areNotificationsEnabled()
                                && nm.getNotificationChannel(Alerts.CHANNEL) != null;
                        Intent i = new Intent(channel ? Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
                                : Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                        if (channel) i.putExtra(Settings.EXTRA_CHANNEL_ID, Alerts.CHANNEL);
                        startActivity(i);
                    } catch (ActivityNotFoundException e) {
                        try {
                            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (ActivityNotFoundException unavailable) {
                            requestingPermission = false;
                            Toast.makeText(this, "Откройте настройки приложения вручную", Toast.LENGTH_SHORT).show();
                        }
                    }
                }).show();
    }

    private void maybeRefreshOnce() {
        if (temporary == null || page != HOME || tempLoading) return;
        long age = System.currentTimeMillis() - tempAttempt;
        if (age >= REFRESH_MS || age < 0) fetchOnce();
    }

    private void fetchOnce() {
        if (temporary == null || tempLoading || !Monitor.awake(this)) return;
        final Trip journey = temporary;
        tempLoading = true;
        tempAttempt = System.currentTimeMillis();
        network.execute(() -> {
            try {
                List<Arrival> items = Moscow.fetch(getApplicationContext(), journey);
                long received = System.currentTimeMillis();
                main.post(() -> {
                    if (temporary != journey || isDestroyed()) return;
                    tempArrivals = items;
                    tempUpdated = received;
                    tempError = null;
                    tempLoading = false;
                    drawArrivals();
                });
            } catch (IOException | RuntimeException e) {
                main.post(() -> {
                    if (temporary != journey || isDestroyed()) return;
                    tempLoading = false;
                    tempError = "Не удалось получить время прибытия. Проверьте подключение и повторите попытку.";
                    drawArrivals();
                });
            }
        });
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            if (page == HOME) {
                if (temporary == null) {
                    Monitor.refresh(MainActivity.this, false);
                    updateSwitch(Monitor.enabled(MainActivity.this));
                }
                else maybeRefreshOnce();
                drawArrivals();
            }
            main.postDelayed(this, 1000);
        }
    };

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (Monitor.saved(this) != null) {
            boolean granted = canNotify();
            if (granted && (requestingPermission || Monitor.enabled(this))) Monitor.enable(this, true);
            if (!granted && Monitor.enabled(this)) Monitor.enable(this, false);
            requestingPermission = false;
            updateSwitch(Monitor.enabled(this) && granted);
            if (temporary == null || Monitor.enabled(this)) Monitor.refresh(this, false);
        }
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
        out.putBoolean("requestingPermission", requestingPermission);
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
        requestingPermission = state.getBoolean("requestingPermission");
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
