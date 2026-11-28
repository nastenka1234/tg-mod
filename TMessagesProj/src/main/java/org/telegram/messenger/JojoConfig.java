package org.telegram.messenger;

/** JojoGram settings. Fill WORKER_URL once (no trailing slash). Empty = JojoGram features are off. */
public class JojoConfig {
    // Example: "https://jojogram-profiles.your-name.workers.dev"
    public static final String WORKER_URL = "https://tg-profiles.zeus-0w05mq.workers.dev";
    // Bot username WITHOUT @ (only needed when the worker runs in verified mode). Example: "JojoGramBot"
    public static final String BOT_USERNAME = "joojoo22_bot";

    public static boolean enabled() {
        return WORKER_URL != null && WORKER_URL.startsWith("https://");
    }

    private static final java.util.regex.Pattern RU = java.util.regex.Pattern.compile("Телеграм\\p{L}*");
    private static final java.util.regex.Pattern AR = java.util.regex.Pattern.compile("تلگرام|تيليجرام|تليجرام|تيليغرام");

    /** Shows the JojoGram name in every UI string (also in language packs that come from the server). */
    public static String brand(String s) {
        if (s == null) return null;
        try {
            if (s.indexOf("://") >= 0 || s.contains("t.me/") || s.contains("tg://")) return s;
            if (s.contains("Telegram")) s = s.replace("Telegram", "JojoGram");
            if (AR.matcher(s).find()) s = AR.matcher(s).replaceAll("JojoGram");
            if (RU.matcher(s).find()) s = RU.matcher(s).replaceAll("JojoGram");
        } catch (Throwable ignore) {
        }
        return s;
    }
}
