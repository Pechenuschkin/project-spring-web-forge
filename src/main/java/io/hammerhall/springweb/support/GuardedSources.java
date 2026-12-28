package io.hammerhall.springweb.support;

import java.util.AbstractMap;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.PropertySourceInfo;
import org.springframework.boot.origin.Origin;
import org.springframework.boot.origin.OriginLookup;
import org.springframework.core.env.CompositePropertySource;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.util.StringUtils;

/**
 * Источники настроек приложения проверки — под присмотром. Правила {@link SettingsGuard} одни для всех: строку смотрят,
 * когда её читают, и отдают дальше ту же строку, какую посмотрели.
 *
 * <p>Живой источник остаётся живым: строка читается заново каждый раз. По имени ({@link #get}) отдают сам источник, который
 * добавили.
 */
final class GuardedSources extends MutablePropertySources {

    private static final String OWN = "помощник";

    private static final String BOOT_VIEW =
            "org.springframework.boot.context.properties.source.ConfigurationPropertySourcesPropertySource";

    private ConfigurableEnvironment environment;
    private PropertySource<?> annotations;
    private Own own;
    private volatile Thread attaching;

    /**
     * Чьи это источники: окружение знает себя только после своего конструктора.
     *
     * @param annotations настройки, которые сам Boot собрал из аннотаций теста среза ({@code @AutoConfigureMockMvc} и
     *                    соседей), — тот самый объект; {@code null} — теста нет
     */
    void belongTo(ConfigurableEnvironment environment, PropertySource<?> annotations) {
        this.environment = environment;
        this.annotations = annotations;
    }

    /** Настройки самого помощника: сильнее остальных, неизменные. Помощник узнаёт их по самому объекту. */
    static final class Own extends MapPropertySource {
        Own(Map<String, Object> settings) {
            super(OWN, Collections.unmodifiableMap(new LinkedHashMap<>(settings)));
        }
    }

    /** Поставить источник помощника первым — тот самый, какой был вначале. */
    void ownFirst() {
        if (own != null) {
            remove(OWN);
            super.addFirst(own);
        }
    }

    private Object ownValue(String property) { return own == null ? null : own.getProperty(property); }

    // ------------------------------------------------------------------ добавляют — под присмотр

    @Override
    public void addFirst(PropertySource<?> source) {
        if (!attached(source)) {
            super.addFirst(watched(source));
        }
    }

    @Override
    public void addLast(PropertySource<?> source) {
        if (!attached(source)) {
            super.addLast(watched(source));
        }
    }

    @Override
    public void addBefore(String relative, PropertySource<?> source) {
        if (!attached(source)) {
            super.addBefore(relative, watched(source));
        }
    }

    @Override
    public void addAfter(String relative, PropertySource<?> source) {
        if (!attached(source)) {
            super.addAfter(relative, watched(source));
        }
    }

    @Override
    public void replace(String name, PropertySource<?> source) {
        if (!attached(source)) {
            super.replace(name, watched(source));
        }
    }

    /** Источник, который добавили, — тот самый объект. */
    @Override
    public PropertySource<?> get(String name) {
        PropertySource<?> found = super.get(name);
        return found instanceof Watched watched ? watched.look().source() : found;
    }

    /** Свод всех источников, через который Boot читает имена свободной записью, — всегда свод этого окружения. */
    private boolean attached(PropertySource<?> source) {
        if (!view(source) || attaching == Thread.currentThread()) {
            return false;
        }
        synchronized (this) {
            attaching = Thread.currentThread();
            try {
                ConfigurationPropertySources.attach(environment);
            } finally {
                attaching = null;
            }
        }
        return true;
    }

    private static boolean view(PropertySource<?> source) { return source.getClass().getName().equals(BOOT_VIEW); }

    @SuppressWarnings("unchecked")
    private PropertySource<?> watched(PropertySource<?> source) {
        if (source instanceof Own ours && (own == null || own == ours)) {
            own = ours;
            return ours;
        }
        // StubPropertySource — пустое место: строк у него нет.
        if (source instanceof Watched || view(source) || source.getClass() == PropertySource.StubPropertySource.class) {
            return source;
        }
        Object inside = source.getSource();
        if (inside instanceof ConfigurableEnvironment) {
            throw SettingsGuard.refusal("Источник «" + source.getName() + "»",
                    "внутри него другое окружение; источник должен отдавать строки сам");
        }
        Look look = Look.of(source, source == annotations, this::ownValue);
        return switch (source) {
            case SystemEnvironmentPropertySource variables -> new Variables(variables, (Map<String, Object>) inside, look);
            case MapPropertySource map -> new Lines(map, (Map<String, Object>) inside, look);
            case CompositePropertySource parts -> new Parts(parts, look);
            case EnumerablePropertySource<?> list -> new Listed(list, inside, look);
            default -> new Silent(source, inside, look);
        };
    }

    // ------------------------------------------------------------------ присмотр

    /** Источник под присмотром. */
    interface Watched extends OriginLookup<String>, PropertySourceInfo {

        Look look();

        @Override default Origin getOrigin(String name) { return OriginLookup.getOrigin(look().source, name); }

        @Override
        default boolean isImmutable() { return look().source instanceof PropertySourceInfo known && known.isImmutable(); }

        @Override default String getPrefix() { return look().prefix; }
    }

    /**
     * Прочесть строку у источника, посмотреть на неё и отдать то, что посмотрели.
     *
     * @param prefix приставка переменных, если источник её назвал; {@code null} — нет
     * @param slice  настройки из аннотаций теста среза
     * @param own    строка помощника с таким именем
     */
    record Look(PropertySource<?> source, String prefix, boolean slice, Function<String, Object> own) {

        static Look of(PropertySource<?> source, boolean slice, Function<String, Object> own) {
            String prefix = source instanceof PropertySourceInfo known ? known.getPrefix() : null;
            return new Look(source, StringUtils.hasText(prefix) ? prefix : null, slice, own);
        }

        Object at(String name) { return seen(name, source.getProperty(name)); }

        Object seen(String name, Object value) {
            return SettingsGuard.checkLine(source instanceof SystemEnvironmentPropertySource ? "Переменная " + name : "Настройки приложения",
                    name, prefix == null ? null : ConfigurationPropertyName.adapt(prefix, '.'), slice, value, own.apply(name));
        }
    }

    private static final class Lines extends MapPropertySource implements Watched {

        private final MapPropertySource lines;
        private final Look look;

        private Lines(MapPropertySource lines, Map<String, Object> inside, Look look) {
            super(lines.getName(), inside);
            this.lines = lines;
            this.look = look;
        }

        @Override public Look look() { return look; }
        @Override public Object getProperty(String name) { return look.at(name); }
        @Override public boolean containsProperty(String name) { return lines.containsProperty(name); }
        @Override public String[] getPropertyNames() { return lines.getPropertyNames(); }
    }

    private static final class Variables extends SystemEnvironmentPropertySource implements Watched {

        private final SystemEnvironmentPropertySource variables;
        private final Look look;

        private Variables(SystemEnvironmentPropertySource variables, Map<String, Object> inside, Look look) {
            super(variables.getName(), new Seen(inside, look));
            this.variables = variables;
            this.look = look;
        }

        @Override public Look look() { return look; }
        @Override public Object getProperty(String name) { return look.at(name); }
        @Override public boolean containsProperty(String name) { return variables.containsProperty(name); }
        @Override public String[] getPropertyNames() { return variables.getPropertyNames(); }
    }

    /** Словарь переменных среды: Boot читает его и напрямую. */
    private static final class Seen extends AbstractMap<String, Object> {

        private final Map<String, Object> lines;
        private final Look look;

        private Seen(Map<String, Object> lines, Look look) {
            this.lines = lines;
            this.look = look;
        }

        @Override public int size() { return lines.size(); }
        @Override public boolean containsKey(Object name) { return lines.containsKey(name); }
        @Override public Object get(Object name) { return look.seen(String.valueOf(name), lines.get(name)); }
        @Override public Object put(String name, Object value) { return lines.put(name, value); }
        @Override public Object remove(Object name) { return lines.remove(name); }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            Set<Entry<String, Object>> seen = new LinkedHashSet<>();
            lines.forEach((name, value) -> seen.add(new SimpleImmutableEntry<>(name, look.seen(name, value))));
            return Collections.unmodifiableSet(seen);
        }
    }

    private static final class Parts extends CompositePropertySource implements Watched {

        private final CompositePropertySource parts;
        private final Look look;

        private Parts(CompositePropertySource parts, Look look) {
            super(parts.getName());
            this.parts = parts;
            this.look = look;
        }

        @Override public Look look() { return look; }
        @Override public Object getProperty(String name) { return look.at(name); }
        @Override public boolean containsProperty(String name) { return parts.containsProperty(name); }
        @Override public String[] getPropertyNames() { return parts.getPropertyNames(); }
        @Override public void addPropertySource(PropertySource<?> part) { parts.addPropertySource(part); }
        @Override public void addFirstPropertySource(PropertySource<?> part) { parts.addFirstPropertySource(part); }
        @Override public Collection<PropertySource<?>> getPropertySources() { return parts.getPropertySources(); }
    }

    private static final class Listed extends EnumerablePropertySource<Object> implements Watched {

        private final EnumerablePropertySource<?> list;
        private final Look look;

        private Listed(EnumerablePropertySource<?> list, Object inside, Look look) {
            super(list.getName(), inside);
            this.list = list;
            this.look = look;
        }

        @Override public Look look() { return look; }
        @Override public Object getProperty(String name) { return look.at(name); }
        @Override public boolean containsProperty(String name) { return list.containsProperty(name); }
        @Override public String[] getPropertyNames() { return list.getPropertyNames(); }
    }

    /** Источник без перечня имён: его спрашивают по имени. */
    private static final class Silent extends PropertySource<Object> implements Watched {

        private final PropertySource<?> any;
        private final Look look;

        private Silent(PropertySource<?> any, Object inside, Look look) {
            super(any.getName(), inside);
            this.any = any;
            this.look = look;
        }

        @Override public Look look() { return look; }
        @Override public Object getProperty(String name) { return look.at(name); }
        @Override public boolean containsProperty(String name) { return any.containsProperty(name); }
    }
}
