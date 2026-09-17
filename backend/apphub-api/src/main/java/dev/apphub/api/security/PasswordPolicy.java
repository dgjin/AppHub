package dev.apphub.api.security;

import java.nio.charset.StandardCharsets;

public final class PasswordPolicy {
    private PasswordPolicy() { }

    public static boolean isValid(String password) {
        if (password == null || password.length() > 72 || password.indexOf('\0') >= 0) {
            return false;
        }
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        return bytes >= 16 && bytes <= 72;
    }
}
