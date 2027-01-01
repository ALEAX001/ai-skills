package app.pora;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import app.pora.Models.Arrival;

/** Both views use the same upcoming arrivals, in the order supplied by Moscow.fetch. */
final class AlertText {
    final List<String> rows = new ArrayList<>(5);
    final String compact;

    AlertText(List<Arrival> arrivals, long now, DateFormat clock, String empty) {
        List<Arrival> upcoming = new ArrayList<>(5);
        int width = 0;
        for (Arrival a : arrivals) {
            if (a.etaMs <= now) continue;
            upcoming.add(a);
            width = Math.max(width, a.line.length());
            if (upcoming.size() == 5) break;
        }
        if (upcoming.isEmpty()) {
            rows.add(empty);
            compact = empty;
            return;
        }
        for (Arrival a : upcoming) {
            String comment;
            if (a.telemetry == 1) {
                comment = a.etaMs - now < 60_000 ? "меньше минуты" : "через " + minutes(a, now) + " мин";
            } else {
                comment = a.telemetry == 0 ? "по расписанию" : "данные табло";
            }
            String line = a.line;
            // A figure space has the width of one digit, keeping the time column steady.
            while (line.length() < Math.min(width, 4)) line += "\u2007";
            rows.add(line + "  " + clock.format(new Date(a.etaMs)) + " · " + comment);
        }

        Arrival first = upcoming.get(0);
        if (upcoming.size() == 1) {
            compact = single(first, now, clock);
            return;
        }
        Arrival second = upcoming.get(1);
        if (first.telemetry == 1 && second.telemetry == 1 && first.line.equals(second.line)) {
            String prefix = first.etaMs - now < 60_000 ? "" : "через ";
            compact = first.line + " · " + prefix + minutes(first, now) + " и " + minutes(second, now) + " мин";
        } else if (first.telemetry != 1 && first.telemetry == second.telemetry) {
            String next = first.line.equals(second.line) ? " и " : " / " + second.line + " · ";
            compact = first.line + " · " + clock.format(new Date(first.etaMs)) + next
                    + clock.format(new Date(second.etaMs)) + source(second);
        } else {
            compact = single(first, now, clock) + " / " + single(second, now, clock);
        }
    }

    private static String single(Arrival a, long now, DateFormat clock) {
        return a.line + " · " + (a.telemetry == 1 ? minutes(a, now) + " мин"
                : clock.format(new Date(a.etaMs)) + source(a));
    }

    private static String minutes(Arrival a, long now) {
        long left = a.etaMs - now;
        return left < 60_000 ? "<1" : Long.toString((left + 59_999) / 60_000);
    }

    private static String source(Arrival a) {
        return a.telemetry == 0 ? " по плану" : " по табло";
    }
}
