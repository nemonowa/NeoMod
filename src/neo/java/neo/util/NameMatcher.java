package neo.util;

import java.util.regex.Pattern;

/**
 * OptiFine の名前の条件 (name=)。そのままの文字・pattern: / ipattern: (* と ?)・regex: / iregex:、先頭の「!」で否定。
 * CIT・ランダムエンティティ・Blockbench の模型で共通に使う。
 */
public record NameMatcher(Pattern pattern, String exact, boolean negate) {
    public static NameMatcher parse(String raw) {
        String s = raw;
        boolean negate = s.startsWith("!");
        if (negate) s = s.substring(1);
        int ci = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        if (s.startsWith("pattern:")) return new NameMatcher(wildcard(s.substring(8), 0), null, negate);
        if (s.startsWith("ipattern:")) return new NameMatcher(wildcard(s.substring(9), ci), null, negate);
        if (s.startsWith("regex:")) return new NameMatcher(Pattern.compile(s.substring(6)), null, negate);
        if (s.startsWith("iregex:")) return new NameMatcher(Pattern.compile(s.substring(7), ci), null, negate);
        return new NameMatcher(null, s, negate);
    }

    /** 名前に合うか。名前が無い (null) ものは、否定の条件にだけ合う (CIT・模型)。 */
    public boolean matches(String name) {
        if (name == null) return negate;
        return test(name);
    }

    /** 名前に合うか。名前が無い (null) ものは、空の名前として比べる (ランダムエンティティ)。 */
    public boolean matchesOrEmpty(String name) {
        return test(name != null ? name : "");
    }

    private boolean test(String name) {
        boolean m = pattern != null ? pattern.matcher(name).matches() : exact.equals(name);
        return m != negate;
    }

    private static Pattern wildcard(String glob, int flags) {
        StringBuilder re = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c == '*') re.append(".*");
            else if (c == '?') re.append('.');
            else re.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(re.toString(), flags);
    }
}
