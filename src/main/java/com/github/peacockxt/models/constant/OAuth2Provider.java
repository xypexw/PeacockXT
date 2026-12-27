package com.github.peacockxt.models.constant;

import java.util.Locale;

public enum OAuth2Provider {

    GOOGLE("GOOGLE");

    private final String value;

    OAuth2Provider(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    public static OAuth2Provider parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (OAuth2Provider p : values()) {
            if (p.value.equals(normalized)) {
                return p;
            }
        }
        return null;
    }
}
