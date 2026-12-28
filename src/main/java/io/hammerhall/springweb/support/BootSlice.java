package io.hammerhall.springweb.support;

import jakarta.servlet.ServletContext;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.AnnotatedGenericBeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.ApplicationContextFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.test.autoconfigure.TestSliceTestContextBootstrapper;
import org.springframework.boot.test.autoconfigure.json.JsonTest;
import org.springframework.boot.test.context.SpringBootContextLoader;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationBeanNameGenerator;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.annotation.MergedAnnotations.SearchStrategy;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.core.type.ClassMetadata;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.BootstrapWith;
import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextLoader;
import org.springframework.test.context.MergedContextConfiguration;
import org.springframework.test.context.TestContextBootstrapper;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.cache.DefaultCacheAwareContextLoaderDelegate;
import org.springframework.test.context.cache.DefaultContextCache;
import org.springframework.test.context.support.DefaultBootstrapContext;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.context.web.WebMergedContextConfiguration;
import org.springframework.web.context.support.GenericWebApplicationContext;

/**
 * Задача на тест среза: ученик пишет класс с {@code @WebMvcTest}, проверка гоняет его на приложении — верном и сломанных.
 *
 * <pre>{@code
 * BootSlice.Result result = BootSlice.of(StoMind0101.OrderPageTest.class)
 *         .component(StoMind0101.OrderPage.class, StoMind0101.PriceDesk.class)
 *         .run();
 * }</pre>
 *
 * <p>Срез — настоящий, Boot: какие классы приложения попадут в контекст, решают аннотации ученика. {@code component} —
 * классы приложения, как если бы их нашло сканирование: контроллер, служба, обработчик ошибок. JUnit решению не виден,
 * поэтому тест — каждый открытый метод без параметров; поля с {@code @Autowired}, {@code @TestBean} заполняются, как всегда.
 * Изоляция — та же, что у {@link BootTask}.
 *
 * <p>Второй вид — тест {@code @JsonTest}: {@link #json}. Приложение и его настройки целиком даёт проверка.
 */
public final class BootSlice {

    private final Class<?> test;
    private final Class<?> json;
    private final Set<Class<?>> components = new LinkedHashSet<>();
    private final Map<String, Object> beans = new LinkedHashMap<>();

    private BootSlice(Class<?> test, Class<?> json) {
        this.test = test;
        this.json = json;
    }

    public static BootSlice of(Class<?> test) { return new BootSlice(test, null); }

    /**
     * Тест {@code @JsonTest} на приложении проверки: из него поднимается только JSON.
     *
     * @param app класс приложения — {@code @SpringBootConfiguration} с настройками JSON
     */
    public static BootSlice json(Class<?> test, Class<?> app) { return new BootSlice(test, app); }

    /** Классы приложения — их увидит сканирование среза. */
    public BootSlice component(Class<?>... types) {
        components.addAll(List.of(types));
        return this;
    }

    /** Объекты проверки, которые есть в приложении всегда, — например, поломка стенда. */
    public BootSlice with(Object... beans) {
        for (Object bean : beans) {
            this.beans.put("core" + this.beans.size() + bean.getClass().getSimpleName(), bean);
        }
        return this;
    }

    /**
     * Чем кончился прогон.
     *
     * @param failures метод → ошибка, только упавшие
     * @param tests    сколько методов-тестов в классе
     * @param context  контекст не поднялся — почему; {@code null} — поднялся
     */
    public record Result(Map<String, Throwable> failures, int tests, Throwable context) {
        public boolean passed() { return context == null && tests > 0 && failures.isEmpty(); }

        /** Одной строкой — для сообщения проверки. */
        public String summary() {
            if (context != null) {
                Throwable root = BootTask.root(context);
                return "контекст теста не поднялся: " + root.getClass().getSimpleName() + " — "
                        + SettingsGuard.firstLines(root.getMessage(), 4);
            }
            if (tests == 0) {
                return "в классе теста нет ни одного открытого метода без параметров";
            }
            return failures.isEmpty() ? "все методы прошли" : failures.entrySet().stream()
                    .map(e -> e.getKey() + ": " + SettingsGuard.firstLines(String.valueOf(e.getValue().getMessage()), 6))
                    .reduce((a, b) -> a + "\n" + b).orElseThrow();
        }
    }

    /** Поднять срез и прогнать все методы-тесты; контекст — свой у каждого прогона. */
    public Result run() {
        Class<? extends Annotation> slice = json == null ? WebMvcTest.class : JsonTest.class;
        if (!AnnotatedElementUtils.hasAnnotation(test, slice)) {
            throw new AssertionError("Над классом " + test.getSimpleName() + " нет @" + slice.getSimpleName() + ".");
        }
        BootTask.refuseScanningTest(test);
        for (Class<?> type : components) {
            BootTask.refuseScanning(type);
        }
        // Тесту @JsonTest настройки даёт проверка: файлов проекта у него нет.
        ProjectFiles project = json == null ? ProjectFiles.of(test.getNestHost()) : new ProjectFiles();
        if (json != null && test.getClassLoader().getResource(ClassOutline.path(json)) == null) {
            project.stand(json);
        }
        ProjectFiles.Resources resources = project.resources(test.getClassLoader());
        BootTask.Plan plan = new BootTask.Plan(List.copyOf(components), List.of(), List.of(), Map.copyOf(beans), false);
        return BootTask.inLoader(resources.getClassLoader(), () -> run(resources, plan));
    }

    private Result run(ProjectFiles.Resources resources, BootTask.Plan plan) {
        List<Method> methods = Arrays.stream(test.getMethods())
                .filter(m -> m.getDeclaringClass() == test && m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())
                        && m.getReturnType() == void.class)
                .sorted(Comparator.comparing(Method::getName)).toList();
        Map<String, Throwable> failures = new LinkedHashMap<>();
        TestContextManager manager = manager(resources, plan);
        try {
            manager.beforeTestClass();
            for (Method method : methods) {
                Object instance = instance();
                try {
                    manager.prepareTestInstance(instance);
                } catch (Exception | LinkageError e) {
                    AssertionError refusal = refusalIn(e);
                    if (refusal != null) {
                        throw refusal;
                    }
                    return new Result(Map.of(), methods.size(), e);
                }
                Throwable thrown = null;
                manager.beforeTestMethod(instance, method);
                try {
                    method.setAccessible(true);
                    method.invoke(instance);
                } catch (InvocationTargetException e) {
                    thrown = e.getCause();
                    failures.put(method.getName(), thrown);
                }
                manager.afterTestMethod(instance, method, thrown);
            }
            manager.afterTestClass();
            return new Result(failures, methods.size(), null);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            if (manager.getTestContext().hasApplicationContext()) {
                manager.getTestContext().markApplicationContextDirty(HierarchyMode.EXHAUSTIVE);
            }
        }
    }

    private static AssertionError refusalIn(Throwable e) {
        for (Throwable t = e; t != null && t != t.getCause(); t = t.getCause()) {
            if (t instanceof AssertionError refusal) {
                return refusal;
            }
        }
        return null;
    }

    private Object instance() {
        try {
            Constructor<?> constructor = test.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Класс " + test.getSimpleName() + " не создать: нужен конструктор без параметров.", e);
        }
    }

    private TestContextManager manager(ProjectFiles.Resources resources, BootTask.Plan plan) {
        Loader loader = new Loader(resources, plan, json == null ? SliceApp.class : json);
        return new TestContextManager(json == null ? in(new WebBootstrapper(loader), test) : in(new JsonBootstrapper(loader), test));
    }

    private static <T extends TestContextBootstrapper> T in(T bootstrapper, Class<?> test) {
        bootstrapper.setBootstrapContext(new DefaultBootstrapContext(test,
                new DefaultCacheAwareContextLoaderDelegate(new DefaultContextCache())));
        return bootstrapper;
    }

    // ------------------------------------------------------------------ срез Boot с приложением проверки

    /** Как у теста среза, но приложение не ищется по пакетам: его даёт проверка. */
    private abstract static class Bootstrapper<A extends Annotation> extends TestSliceTestContextBootstrapper<A> {
        final Loader loader;

        Bootstrapper(Loader loader) { this.loader = loader; }

        @Override
        protected Class<?>[] getOrFindConfigurationClasses(MergedContextConfiguration config) { return new Class<?>[] {loader.app}; }

        @Override
        protected ContextLoader resolveContextLoader(Class<?> testClass, List<ContextConfigurationAttributes> attributes) { return loader; }
    }

    private static final class WebBootstrapper extends Bootstrapper<WebMvcTest> {
        WebBootstrapper(Loader loader) { super(loader); }

        @Override
        protected MergedContextConfiguration processMergedContextConfiguration(MergedContextConfiguration config) {
            return new WebMergedContextConfiguration(super.processMergedContextConfiguration(config), "");
        }
    }

    /**
     * Тест {@code @JsonTest}: настройки приложения даёт проверка. Что в тесте своего, решает сам Spring: то, что он собрал по
     * классу, сверяют с тем, что он собирает по одной {@code @JsonTest}.
     */
    private static final class JsonBootstrapper extends Bootstrapper<JsonTest> {

        /** Тест, над которым одна {@code @JsonTest}. */
        @JsonTest
        private static final class Bare {}

        /** Бины теста — не настройки: {@code @Import}, {@code @TestBean}, отбор классов. */
        private static final Set<String> BEANS = Set.of("org.springframework.boot.test.context.ImportsContextCustomizer",
                "org.springframework.boot.test.context.filter.annotation.TypeExcludeFiltersContextCustomizer",
                "org.springframework.test.context.bean.override.BeanOverrideContextCustomizer");

        JsonBootstrapper(Loader loader) { super(loader); }

        @Override
        protected ContextLoader resolveContextLoader(Class<?> test, List<ContextConfigurationAttributes> attributes) {
            List<Class<?>> assemblies = assemblies(test);
            if (!assemblies.equals(assemblies(Bare.class))
                    || attributes.stream().anyMatch(own -> own.getContextLoaderClass() != ContextLoader.class)) {
                throw new AssertionError("Тест " + test.getSimpleName()
                        + " собирает одна @JsonTest: убери с него аннотацию, которая собирает его по-своему.");
            }
            return super.resolveContextLoader(test, attributes);
        }

        /** Чем Spring собирал бы тест: у каждой аннотации теста — своя сборка. */
        private static List<Class<?>> assemblies(Class<?> test) {
            return MergedAnnotations.search(SearchStrategy.TYPE_HIERARCHY).withEnclosingClasses(type -> true).from(test)
                    .stream(BootstrapWith.class).<Class<?>>map(own -> own.getClass("value")).distinct().toList();
        }

        @Override
        protected MergedContextConfiguration processMergedContextConfiguration(MergedContextConfiguration config) {
            MergedContextConfiguration ready = super.processMergedContextConfiguration(config);
            if (ready.getTestClass() != Bare.class
                    && !settings(ready).equals(settings(in(new JsonBootstrapper(loader), Bare.class).buildMergedContextConfiguration()))) {
                throw new AssertionError("Настройки приложения даёт проверка: убери свои с класса " + ready.getTestClass().getSimpleName() + ".");
            }
            return ready;
        }

        /** Всё, чем класс теста меняет настройки приложения. */
        private static List<Object> settings(MergedContextConfiguration config) {
            Set<ContextCustomizer> customizers = new LinkedHashSet<>(config.getContextCustomizers());
            customizers.removeIf(one -> BEANS.contains(one.getClass().getName()));
            return List.of(List.of(config.getPropertySourceProperties()), config.getPropertySourceDescriptors(),
                    List.of(config.getActiveProfiles()), List.of(config.getLocations()), config.getContextInitializerClasses(),
                    customizers, config.getParent() == null);
        }
    }

    private static final class Loader extends SpringBootContextLoader {
        private final ProjectFiles.Resources resources;
        private final BootTask.Plan plan;
        private final Class<?> app;
        private PropertySource<?> annotations;

        Loader(ProjectFiles.Resources resources, BootTask.Plan plan, Class<?> app) {
            this.resources = resources;
            this.plan = plan;
            this.app = app;
        }

        @Override
        public ApplicationContext loadContext(MergedContextConfiguration config) throws Exception {
            annotations = annotations(config);
            return super.loadContext(config);
        }

        /** Настройки, которые Boot собрал из аннотаций теста: тот самый источник, который он сейчас добавит в приложение. */
        private static PropertySource<?> annotations(MergedContextConfiguration config) {
            for (ContextCustomizer customizer : config.getContextCustomizers()) {
                if (customizer.getClass().getName().equals("org.springframework.boot.test.context.PropertyMappingContextCustomizer")) {
                    try {
                        var source = customizer.getClass().getDeclaredField("propertySource");
                        source.setAccessible(true);
                        return (PropertySource<?>) source.get(customizer);
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("Настройки из аннотаций теста не нашлись", e);
                    }
                }
            }
            return null;
        }

        /** Контейнер — на той же фабрике бинов, что у {@link BootTask}. */
        @Override
        protected ApplicationContextFactory getApplicationContextFactory(MergedContextConfiguration config) {
            return type -> type == WebApplicationType.SERVLET ? new SliceContext() : new GenericApplicationContext(new BootTask.LockedBeanFactory());
        }

        @Override
        protected SpringApplication getSpringApplication() {
            // Классы приложения сканирует SliceComponents — через фильтр среза, поэтому источниками их не даём.
            return BootTask.application(resources, getEnvironment(), new BootTask.Plan(List.of(), List.of(), List.of(),
                    withComponents(), false), app);
        }

        private Map<String, Object> withComponents() {
            Map<String, Object> all = new LinkedHashMap<>(plan.beans());
            all.put(COMPONENTS, new Components(plan.sources()));
            return all;
        }

        @Override
        protected ConfigurableEnvironment getEnvironment() {
            // Срез не печатает запрос в System.out: иначе вывод мешает разбору вердикта.
            return new BootTask.Environment(Map.of("spring.test.mockmvc.print", "none"), annotations);
        }

        /** Свойства из {@code @WebMvcTest(properties = …)} — тоже текст решения. */
        @Override
        protected String[] getInlinedProperties(MergedContextConfiguration config) {
            String[] own = super.getInlinedProperties(config);
            TestPropertySourceUtils.convertInlinedPropertiesToMap(own).forEach((name, value) -> {
                SettingsGuard.checkName("@WebMvcTest(properties = …)", name);
                SettingsGuard.checkValue("@WebMvcTest(properties = …)", name, value);
            });
            return own;
        }
    }

    /** Контейнер среза: папки веб-приложения нет, как у {@link BootTask}, — её место занято с самого начала. */
    private static final class SliceContext extends GenericWebApplicationContext {
        SliceContext() { super(new BootTask.LockedBeanFactory(), BootTask.noWebFiles()); }

        @Override public void setServletContext(ServletContext context) {}
    }

    private static final String COMPONENTS = "bootSliceComponents";

    private record Components(List<Class<?>> types) {}

    @SpringBootConfiguration(proxyBeanMethods = false)
    @Import(SliceComponents.class)
    static class SliceApp {}

    /** Сканирование приложения: каждый класс проходит через фильтр среза, как у {@code @SpringBootApplication}. */
    static final class SliceComponents implements ImportBeanDefinitionRegistrar {
        @Override
        public void registerBeanDefinitions(AnnotationMetadata metadata, BeanDefinitionRegistry registry) {
            ConfigurableListableBeanFactory beans = (ConfigurableListableBeanFactory) registry;
            TypeExcludeFilter filter = new TypeExcludeFilter();
            filter.setBeanFactory(beans);
            for (Class<?> type : beans.getBean(COMPONENTS, Components.class).types()) {
                try {
                    if (filter.match(new Reflected(type), new ByReflection(type.getClassLoader()))) {
                        continue;
                    }
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                AnnotatedGenericBeanDefinition definition = new AnnotatedGenericBeanDefinition(type);
                registry.registerBeanDefinition(AnnotationBeanNameGenerator.INSTANCE.generateBeanName(definition, registry), definition);
            }
        }
    }

    private record ByReflection(ClassLoader loader) implements MetadataReaderFactory {
        @Override
        public MetadataReader getMetadataReader(String className) throws IOException {
            try {
                return new Reflected(Class.forName(className, false, loader));
            } catch (ClassNotFoundException e) {
                throw new IOException(e);
            }
        }

        @Override public MetadataReader getMetadataReader(Resource resource) { throw new UnsupportedOperationException(); }
        @Override public ResourceLoader getResourceLoader() { return new DefaultResourceLoader(loader); }
    }

    /** Метаданные класса — отражением, а не чтением байтов: у классов стенда файлов нет. */
    private record Reflected(Class<?> type) implements MetadataReader {
        @Override public Resource getResource() { throw new UnsupportedOperationException(); }
        @Override public ClassMetadata getClassMetadata() { return getAnnotationMetadata(); }
        @Override public AnnotationMetadata getAnnotationMetadata() { return AnnotationMetadata.introspect(type); }
    }
}
