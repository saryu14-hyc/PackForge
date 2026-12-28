package com.packforge.packmerger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Compiles glob patterns and validates pack-relative paths against traversal and OS junk files.
 */
public final class PackExclusions {

    private static final Set<String> IGNORED_FILES = Set.of(".ds_store", "thumbs.db", "desktop.ini");
    private final List<Pattern> rules;

    private PackExclusions(List<Pattern> rules) {
        this.rules = rules;
    }

    public boolean matches(String path) {
        String normalized = path.replace('\\', '/');
        for (Pattern rule : this.rules) {
            if (rule.matcher(normalized).matches()) {
                return true;
            }
        }
        return false;
    }

    public static boolean isSafePackPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || rawPath.startsWith("/") || rawPath.indexOf(':') >= 0) {
            return false;
        }
        String[] parts = rawPath.split("/", -1);
        for (String part : parts) {
            if ("..".equals(part) || ".".equals(part) || "__MACOSX".equalsIgnoreCase(part)) {
                return false;
            }
        }
        String fileName = parts[parts.length - 1].toLowerCase(Locale.ROOT);
        return !IGNORED_FILES.contains(fileName);
    }

    public static PackExclusions compile(List<String> globs, Consumer<String> warningSink) {
        List<Pattern> compiled = new ArrayList<>(globs.size());
        for (String glob : globs) {
            if (glob == null || glob.isBlank() || glob.startsWith("!") || containsUnsupportedMeta(glob)) {
                if (warningSink != null) {
                    warningSink.accept("Rule exclude dilewati (gunakan /, *, ?, **): " + glob);
                }
                continue;
            }
            StringBuilder regex = new StringBuilder("^");
            for (int i = 0; i < glob.length(); i++) {
                char c = glob.charAt(i);
                if (c == '*') {
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                        i++;
                        if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                            regex.append("(?:.*/)?");
                            i++;
                        } else {
                            regex.append(".*");
                        }
                    } else {
                        regex.append("[^/]*");
                    }
                } else if (c == '?') {
                    regex.append("[^/]");
                } else {
                    regex.append(Pattern.quote(String.valueOf(c)));
                }
            }
            regex.append('$');
            compiled.add(Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE));
        }
        return new PackExclusions(compiled);
    }

    private static boolean containsUnsupportedMeta(String glob) {
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '{' || c == '}' || c == '[' || c == ']' || c == '\\') {
                return true;
            }
        }
        return false;
    }
}
