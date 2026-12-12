package vn.edu.fpt.faaps.auth.service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** The one password rule for registration, password change and password reset. */
public final class PasswordPolicy {
    public static final String STRENGTH_MESSAGE =
            "Password must be 8 to 72 characters with an uppercase letter, a lowercase letter, a digit "
                    + "and a special character";
    public static final String PERSONAL_INFO_MESSAGE = "Password must not contain your Student ID, name or email";

    private static final Pattern LOWER = Pattern.compile("[a-z]");
    private static final Pattern UPPER = Pattern.compile("[A-Z]");
    private static final Pattern DIGIT = Pattern.compile("\\d");
    private static final Pattern SPECIAL = Pattern.compile("[^A-Za-z0-9]");

    private PasswordPolicy() {
    }

    public static boolean isStrong(String password) {
        return password != null && password.length() >= 8 && password.length() <= 72
                && LOWER.matcher(password).find() && UPPER.matcher(password).find()
                && DIGIT.matcher(password).find() && SPECIAL.matcher(password).find();
    }

    /**
     * True when the password contains the Student ID, a word of the name, or the part of the email before "@".
     * Any of the three may be null or blank.
     */
    public static boolean containsPersonalInfo(String password, String fullName, String email, String studentCode) {
        String target = fold(password);
        String code = fold(studentCode);
        String name = fold(fullName);
        String address = email == null ? "" : email;
        int at = address.indexOf('@');
        String emailName = fold(at < 0 ? address : address.substring(0, at));

        List<String> parts = new ArrayList<>();
        addIfLongEnough(parts, code, 3);
        if (code.length() > 2) {
            addIfLongEnough(parts, code.substring(2), 6);
        }
        addIfLongEnough(parts, name.replaceAll("\\s+", ""), 3);
        for (String word : name.split("\\s+")) {
            addIfLongEnough(parts, word, 3);
        }
        addIfLongEnough(parts, emailName, 3);
        return parts.stream().anyMatch(target::contains);
    }

    private static void addIfLongEnough(List<String> parts, String part, int minLength) {
        if (part.length() >= minLength) {
            parts.add(part);
        }
    }

    private static String fold(String value) {
        String plain = Normalizer.normalize(value == null ? "" : value.strip(), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .replace('đ', 'd').replace('Đ', 'D');
        return plain.toLowerCase(Locale.ROOT);
    }
}
