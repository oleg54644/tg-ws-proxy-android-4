package io.github.tgwsproxy;

import io.github.tgwsproxy.core.Logger;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** In-memory ring buffer of log lines shown on the main screen. */
public final class AppLog implements Logger {
    public static final AppLog INSTANCE = new AppLog();
    private static final int MAX_LINES = 400;

    // Hide domains (except telegram.org) so shared screenshots do not leak fallback domains.
    private static final Pattern DOMAIN = Pattern.compile(
            "(?<![\\w-])(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)+[a-zA-Z]{2,}(?![\\w-])");

    private final List<String> lines = new ArrayList<String>();
    private final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private long version = 0;

    private AppLog() {}

    @Override
    public synchronized void log(String level, String message) {
        String line = fmt.format(new Date()) + " " + pad(level) + " " + censor(message);
        lines.add(line);
        while (lines.size() > MAX_LINES) lines.remove(0);
        version++;
    }

    public synchronized void clear() {
        lines.clear();
        version++;
    }

    public synchronized long version() {
        return version;
    }

    public synchronized String text() {
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        return sb.toString();
    }

    private static String pad(String level) {
        return (level + "    ").substring(0, 5);
    }

    static String censor(String s) {
        Matcher m = DOMAIN.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String d = m.group();
            String low = d.toLowerCase(Locale.ROOT);
            String rep = d;
            if (!(low.equals("telegram.org") || low.endsWith(".telegram.org") || low.endsWith(".log"))) {
                String[] parts = d.split("\\.");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < parts.length; i++) {
                    if (i > 0) sb.append('.');
                    String p = parts[i];
                    if (i == parts.length - 1) {
                        sb.append(p);
                    } else {
                        int keep = p.length() / 2;
                        sb.append(p, 0, keep);
                        for (int k = keep; k < p.length(); k++) sb.append('*');
                    }
                }
                rep = sb.toString();
            }
            m.appendReplacement(out, Matcher.quoteReplacement(rep));
        }
        m.appendTail(out);
        return out.toString();
    }
}
