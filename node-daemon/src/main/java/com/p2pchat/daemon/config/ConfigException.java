package com.p2pchat.daemon.config;

/**
 * A configuration problem the user must fix before the daemon can start. The message always names
 * the offending key, flag or file so a first-time user can find it without reading source
 * (pre-m6h-hardening-plan.md A-4a: "an error that names the offending key").
 */
public final class ConfigException extends Exception {

    public ConfigException(String message) {
        super(message);
    }

    public ConfigException(String message, Throwable cause) {
        super(message, cause);
    }
}
