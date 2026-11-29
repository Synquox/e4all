package link.e4all;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public final class E4allTranslations {
    private static final Gson GSON = new Gson();
    private static final Pattern UNSUPPORTED_FORMAT_PATTERN = Pattern.compile("%(\\d+\\$)?[\\d.]*[df]");
    private static final String SENTINEL_KEY = "text.e4all_minecraft.chatbox.hosted";
    private static final String SENTINEL_NEW_KEY = "text.e4all_minecraft.conninfo.usage";

    private E4allTranslations() {}

    public static void ensureInstalled() {
        try {
            onLanguageInjected(Language.getInstance());
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: could not pre-install translation fallback", t);
        }
    }

    public static void onLanguageInjected(Language language) {
        if (language == null || language instanceof FallbackLanguage) {
            return;
        }
        try {
            if (language.has(SENTINEL_KEY) && language.has(SENTINEL_NEW_KEY)) {
                return;
            }
            Map<String, String> translations = loadBundledTranslations(detectSelectedLanguageCode());
            if (translations.isEmpty()) {
                return;
            }
            Language.inject(new FallbackLanguage(language, translations));
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all: failed to apply translation fallback", t);
        }
    }

    static Map<String, String> loadBundledTranslations(String selectedCode) {
        Map<String, String> map = new HashMap<>();
        loadLocaleInto("en_us", map);
        if (selectedCode != null && !selectedCode.isEmpty() && !"en_us".equalsIgnoreCase(selectedCode)) {
            loadLocaleInto(selectedCode.toLowerCase(Locale.ROOT), map);
        }
        return map.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    private static void loadLocaleInto(String code, Map<String, String> out) {
        String[] paths = {
                "/assets/e4all/lang/" + code + ".json",
                "/assets/e4mc_minecraft/lang/" + code + ".json"
        };
        for (String path : paths) {
            try (InputStream in = E4allTranslations.class.getResourceAsStream(path)) {
                if (in == null) continue;
                try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    JsonObject obj = GSON.fromJson(reader, JsonObject.class);
                    if (obj == null) return;
                    for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                        JsonElement val = entry.getValue();
                        if (val != null && val.isJsonPrimitive()) {
                            String formatted = UNSUPPORTED_FORMAT_PATTERN.matcher(val.getAsString()).replaceAll("%$1s");
                            out.put(entry.getKey(), formatted);
                        }
                    }
                    return;
                }
            } catch (Throwable t) {
                E4allClient.LOGGER.debug("e4all: failed reading bundled lang file {}", path, t);
            }
        }
    }

    private static String detectSelectedLanguageCode() {
        try {
            if (!Agnos.isClient()) {
                return "en_us";
            }
        } catch (Throwable ignored) {}

        try {
            Object mc = Mirror.getMinecraft();
            if (mc == null) return "en_us";

            Object langManager = invokeNoArg(mc, "getLanguageManager", "method_1526", "m_91102_");
            if (langManager != null) {
                Object selected = invokeNoArg(langManager, "getSelected", "method_4669", "m_118981_");
                if (selected instanceof String code && !code.isEmpty()) {
                    return code;
                }
                if (selected != null) {
                    Object codeObj = invokeNoArg(selected, "getCode", "method_4676", "m_118993_");
                    if (codeObj instanceof String code && !code.isEmpty()) {
                        return code;
                    }
                }
            }
        } catch (Throwable ignored) {}

        return "en_us";
    }

    private static Object invokeNoArg(Object target, String... names) {
        if (target == null) return null;
        for (String name : names) {
            try {
                Method m = target.getClass().getMethod(name);
                return m.invoke(target);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static final class FallbackLanguage extends Language {
        private final Language delegate;
        private final Map<String, String> translations;

        private FallbackLanguage(Language delegate, Map<String, String> translations) {
            this.delegate = delegate;
            this.translations = translations;
        }

        @Override
        public String getOrDefault(String key) {
            if (delegate.has(key)) {
                return delegate.getOrDefault(key);
            }
            String value = translations.get(key);
            return value != null ? value : key;
        }

        @Override
        public String getOrDefault(String key, String defaultValue) {
            if (delegate.has(key)) {
                return delegate.getOrDefault(key, defaultValue);
            }
            String value = translations.get(key);
            return value != null ? value : defaultValue;
        }

        @Override
        public boolean has(String key) {
            return delegate.has(key) || translations.containsKey(key);
        }

        @Override
        public boolean isDefaultRightToLeft() {
            return delegate.isDefaultRightToLeft();
        }

        @Override
        public FormattedCharSequence getVisualOrder(FormattedText text) {
            return delegate.getVisualOrder(text);
        }
    }
}
