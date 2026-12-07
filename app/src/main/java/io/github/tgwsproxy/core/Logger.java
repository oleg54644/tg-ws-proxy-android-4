package io.github.tgwsproxy.core;

/** Minimal logging sink so the core has no dependency on Android. */
public interface Logger {
    /** @param level one of DEBUG, INFO, WARN, ERROR */
    void log(String level, String message);
}
