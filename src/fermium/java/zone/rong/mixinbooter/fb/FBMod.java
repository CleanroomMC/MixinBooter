package zone.rong.mixinbooter.fb;

import net.minecraft.launchwrapper.Launch;
import net.minecraftforge.fml.relauncher.FMLInjectionData;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.logging.ILogger;
import org.spongepowered.asm.mixin.transformer.Config;
import org.spongepowered.asm.service.MixinService;
import zone.rong.mixinbooter.Tags;
import zone.rong.mixinbooter.service.ModDiscoverer;
import zone.rong.mixinbooter.util.ConditionalMixin;
import zone.rong.mixinbooter.util.Environment;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.function.Supplier;
import java.util.stream.Collectors;

// Unlike FB, which was always active, nothing here takes effect unless a mod depends on it
public final class FBMod {

    public static final String ID = "fermiumbooter";
    public static final String API_VERSION = "1.7.0";

    // FB only exists for 1.12.2
    private static final boolean AVAILABLE = "1.12.2".equals(Environment.minecraftVersion());

    private static final String CONFIG_CLASS = "Lfermiumbooter/annotations/MixinConfig";
    private static final String CONFIG_DESC = CONFIG_CLASS + ";";
    private static final String TOGGLE_DESC = CONFIG_CLASS + "$MixinToggle;";
    private static final String COMPAT_DESC = CONFIG_CLASS + "$CompatHandling;";
    private static final String COMPAT_CONTAINER_DESC = CONFIG_CLASS + "$CompatHandlingContainer;";
    private static final String CONFIG_TOGGLE_DESC = CONFIG_CLASS + "$ConfigToggle;";
    private static final String CONFIG_TOGGLE_CONTAINER_DESC = CONFIG_CLASS + "$ConfigToggleContainer;";
    private static final String CONFIG_NAME_DESC = "Lnet/minecraftforge/common/config/Config$Name;";

    private static final Set<File> dependents = new LinkedHashSet<>();
    private static final List<File> toggleJars = new ArrayList<>();
    private static final Map<String, List<Supplier<Boolean>>> earlyQueue = new LinkedHashMap<>();
    private static final Map<String, List<Supplier<Boolean>>> lateQueue = new LinkedHashMap<>();
    private static final List<Toggle> toggles = new ArrayList<>();
    private static final List<String> classloadEarly = new ArrayList<>();
    private static final List<String> removals = new ArrayList<>();
    // Mods may toggle a configuration and enqueue it too, either one adds it
    private static final Set<String> toggled = new HashSet<>();
    private static final Map<String, Boolean> mixins = new ConcurrentHashMap<>();

    private static boolean apiUsed, decided, earlyApplied, lateApplied;

    private FBMod() { }

    public static boolean isEnabled() {
        return AVAILABLE && (!dependents.isEmpty() || apiUsed);
    }

    public static void enqueue(boolean late, String configuration, Supplier<Boolean> supplier) {
        if (configuration == null || configuration.trim().isEmpty() || supplier == null) {
            logger().error("Ignoring mixin configuration [{}] as it or its supplier is missing.", configuration);
            return;
        }
        markApiUsed();
        if (decided && !isEnabled()) {
            logger().warn("Ignoring mixin configuration [{}] as no mod depends on {}.", configuration, ID);
            return;
        }
        if (late ? lateApplied : earlyApplied) {
            apply(configuration, Collections.singletonList(supplier));
        } else {
            (late ? lateQueue : earlyQueue).computeIfAbsent(configuration, k -> new ArrayList<>()).add(supplier);
        }
    }

    public static void remove(String configuration) {
        if (configuration == null || configuration.trim().isEmpty()) {
            return;
        }
        markApiUsed();
        if (!decided) {
            removals.add(configuration);
        } else if (isEnabled()) {
            logger().info("Blacklisting {} as it was requested to be removed.", configuration);
            Config.blacklist(configuration);
        }
    }

    // FB added every mod jar to the classloader so early mixins could target mod classes.
    // CleanMix only resolves targets once they are transformed, so that is not needed here.
    public static void applyEarly() {
        if (AVAILABLE) {
            scan();
        }
        decided = true;
        if (isEnabled() || AVAILABLE && ModDiscoverer.isModPresent(ID)) {
            FMLInjectionData.containers.add(FBModContainer.class.getName());
        }
        if (!isEnabled()) {
            return;
        }
        logger().info("Enabling {} support, depended on by {}{}.", ID, dependents.stream()
                        .map(File::getName)
                        .collect(Collectors.toList()), apiUsed ? " and coremods calling its API" : "");
        MixinSquared.install();
        for (String configuration : removals) {
            logger().info("Blacklisting {} as it was requested to be removed.", configuration);
            Config.blacklist(configuration);
        }
        for (File jar : toggleJars) {
            ModDiscoverer.addToClassLoader(jar);
        }
        for (String className : classloadEarly) {
            try {
                Class.forName(className, true, Launch.classLoader);
            } catch (Throwable t) {
                logger().error("Failed to load {} early.", className, t);
            }
        }
        for (Toggle toggle : toggles) {
            if (toggle.conditional().register()) {
                toggled.addAll(toggle.configurations);
            }
        }
        drain(earlyQueue);
        earlyApplied = true;
    }

    public static void applyLate() {
        if (isEnabled()) {
            drain(lateQueue);
            lateApplied = true;
        }
    }

    public static boolean shouldApply(String mixinClassName) {
        return mixins.computeIfAbsent(mixinClassName, FBMod::evaluate);
    }

    private static boolean evaluate(String mixinClassName) {
        ClassNode node;
        try {
            node = MixinService.getService().getBytecodeProvider().getClassNode(mixinClassName, false);
        } catch (ClassNotFoundException | IOException e) {
            logger().error("Failed to read the toggles of mixin {}, applying it.", mixinClassName, e);
            return true;
        }
        List<Option> options = new ArrayList<>();
        List<Map<String, Object>> compat = new ArrayList<>();
        for (List<AnnotationNode> annotations : Arrays.asList(node.visibleAnnotations, node.invisibleAnnotations)) {
            if (annotations == null) {
                continue;
            }
            for (AnnotationNode annotation : annotations) {
                switch (annotation.desc) {
                    case CONFIG_TOGGLE_DESC:
                        option(mixinClassName, values(annotation), options);
                        break;
                    case CONFIG_TOGGLE_CONTAINER_DESC:
                        for (Map<String, Object> toggle : nested(annotation)) {
                            option(mixinClassName, toggle, options);
                        }
                        break;
                    case COMPAT_DESC:
                        compat.add(values(annotation));
                        break;
                    case COMPAT_CONTAINER_DESC:
                        compat.addAll(nested(annotation));
                        break;
                }
            }
        }
        return new Toggle(Collections.singletonList(mixinClassName), options, compat).conditional().test();
    }

    private static void option(String mixinClassName, Map<String, Object> toggle, List<Option> options) {
        String file = string(toggle, "file");
        String name = string(toggle, "name");
        if (file == null || name == null) {
            logger().error("Ignoring a toggle of mixin {} as it has no file or name.", mixinClassName);
            return;
        }
        String toCompare = string(toggle, "toCompare");
        options.add(new Option(file, string(toggle, "category"), name, null,
                !Boolean.FALSE.equals(toggle.get("defaultEnabled")), condition(toggle),
                toCompare == null ? "" : toCompare));
    }

    private static Map<String, Object> values(AnnotationNode annotation) {
        Map<String, Object> values = new HashMap<>();
        if (annotation.values != null) {
            for (int i = 0; i < annotation.values.size(); i += 2) {
                Object value = annotation.values.get(i + 1);
                values.put((String) annotation.values.get(i),
                        value instanceof String[] ? ((String[]) value)[1] : value);
            }
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> nested(AnnotationNode container) {
        Object value = values(container).get("value");
        if (!(value instanceof List)) {
            return Collections.emptyList();
        }
        return ((List<AnnotationNode>) value).stream().map(FBMod::values).collect(Collectors.toList());
    }

    private static String condition(Map<String, Object> values) {
        Object condition = values.get("condition");
        return condition instanceof String ? (String) condition : "TRUE";
    }

    private static String string(Map<String, Object> values, String key) {
        Object value = values.get(key);
        return value instanceof String && !((String) value).isEmpty() ? (String) value : null;
    }

    // FB reads every class of every jar for @MixinConfig
    // ModDiscoverer finds them while walking the jars depending on it, and coremods which do not always declare it
    private static void scan() {
        for (Map.Entry<File, Boolean> entry : ModDiscoverer.coremodsAndDependents(ID).entrySet()) {
            File source = entry.getKey();
            List<Toggle> sourceToggles = new ArrayList<>();
            List<String> sourceClassloadEarly = new ArrayList<>();
            List<String> classes = ModDiscoverer.fermiumConfigClasses(source);
            if (!classes.isEmpty()) {
                try (JarFile jar = new JarFile(source)) {
                    for (String name : classes) {
                        ClassScanner scanner = new ClassScanner();
                        try (InputStream in = jar.getInputStream(jar.getEntry(name))) {
                            new ClassReader(in).accept(scanner, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                        }
                        scanner.record(sourceToggles, sourceClassloadEarly);
                    }
                } catch (IOException e) {
                    logger().error("Failed to read {} for its mixin toggles.", source.getName(), e);
                    continue;
                }
            }
            if (entry.getValue() || !sourceToggles.isEmpty() || !sourceClassloadEarly.isEmpty()) {
                dependents.add(source);
                if (!sourceToggles.isEmpty() || !sourceClassloadEarly.isEmpty()) {
                    toggleJars.add(source);
                }
                toggles.addAll(sourceToggles);
                classloadEarly.addAll(sourceClassloadEarly);
            }
        }
    }

    private static void drain(Map<String, List<Supplier<Boolean>>> queue) {
        for (Map.Entry<String, List<Supplier<Boolean>>> entry : queue.entrySet()) {
            apply(entry.getKey(), entry.getValue());
        }
        queue.clear();
    }

    private static void apply(String configuration, List<Supplier<Boolean>> suppliers) {
        if (toggled.contains(configuration)) {
            return;
        }
        boolean enabled = false;
        for (Supplier<Boolean> supplier : suppliers) {
            try {
                enabled |= Boolean.TRUE.equals(supplier.get());
            } catch (Throwable t) {
                logger().error("Failed to evaluate whether [{}] should be added.", configuration, t);
            }
        }
        ConditionalMixin.of(enabled, configuration).register();
    }

    // Calls made before applyEarly decides come from coremods which do not always declare the dependency
    private static void markApiUsed() {
        if (!decided) {
            apiUsed = true;
        }
    }

    private static ILogger logger() {
        return MixinService.getService().getLogger(Tags.MOD_NAME + "|FBAPI");
    }

    /**
     * Toggles the mixin configurations it adds, or the mixin class it applies, when every option is on.
     */
    private static final class Toggle {

        private final List<String> configurations;
        private final List<Option> options;
        private final List<Map<String, Object>> compat;

        private Toggle(List<String> configurations, List<Option> options, List<Map<String, Object>> compat) {
            this.configurations = configurations;
            this.options = options;
            this.compat = compat;
        }

        private ConditionalMixin conditional() {
            String[] names = this.configurations.toArray(new String[0]);
            boolean enabled = true;
            for (Option option : this.options) {
                if (!option.isOn(Arrays.toString(names))) {
                    enabled = false;
                    break;
                }
            }
            ConditionalMixin conditional = ConditionalMixin.of(enabled, names);
            for (Map<String, Object> mod : this.compat) {
                String modId = string(mod, "modid");
                if (modId == null) {
                    continue;
                }
                boolean desired = !Boolean.FALSE.equals(mod.get("desired"));
                boolean disables = !Boolean.FALSE.equals(mod.get("disableMixin"));
                if (desired) {
                    conditional = disables ? conditional.requires(modId) : conditional.recommends(modId);
                } else {
                    conditional = disables ? conditional.conflicts(modId) : conditional.discourages(modId);
                }
                String name = string(mod, "modName");
                String range = string(mod, "targetVersionRange");
                String reason = string(mod, "reason");
                if (name != null) {
                    conditional.named(name);
                }
                if (range != null) {
                    try {
                        conditional.version(range);
                    } catch (IllegalArgumentException ignored) {
                        // FB ignores invalid ranges instead of counting them as a mismatch
                    }
                }
                if (reason != null) {
                    conditional.because(reason);
                }
            }
            return conditional;
        }

    }

    private static final class Option {

        private final String file, category, name, type, condition, toCompare;
        private final boolean defaultValue;

        private Option(String file, String category, String name, String type, boolean defaultValue, String condition,
                       String toCompare) {
            this.file = file;
            this.category = category;
            this.name = name;
            this.type = type;
            this.defaultValue = defaultValue;
            this.condition = condition;
            this.toCompare = toCompare;
        }

        private boolean isOn(String subject) {
            ConfigFile.Entry entry = ConfigFile.of(this.file).find(this.category, this.name, this.type);
            if (entry == null) {
                return this.defaultValue;
            }
            Boolean met = entry.meets(this.condition, this.toCompare);
            if (met == null) {
                logger().error("Skipping {} as {} does not fit the value of {} in {}.cfg.", subject, this.condition,
                        this.name, this.file);
                return false;
            }
            return met;
        }

    }

    /**
     * Reads a {@code @MixinConfig} class's toggles. Annotation elements are always compile-time constants,
     * so values are read straight from the bytecode without loading the class.
     */
    private static final class ClassScanner extends ClassVisitor {

        private final List<ToggleField> fields = new ArrayList<>();

        private String className;
        private AnnotationValues mixinConfig;

        private ClassScanner() {
            super(Opcodes.ASM5);
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.className = name.replace('/', '.');
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return CONFIG_DESC.equals(descriptor) ? this.mixinConfig = new AnnotationValues(null) : null;
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            // Class annotations are visited before fields
            if (this.mixinConfig == null) {
                return null;
            }
            ToggleField field = new ToggleField(name);
            this.fields.add(field);
            return field;
        }

        private void record(List<Toggle> toggles, List<String> classloadEarly) {
            String config = this.mixinConfig == null ? null : this.mixinConfig.string("name");
            if (config == null) {
                return;
            }
            if (Boolean.TRUE.equals(this.mixinConfig.values.get("classloadEarly"))) {
                classloadEarly.add(this.className);
            }
            for (ToggleField field : this.fields) {
                if (field.toggle == null) {
                    continue;
                }
                Map<String, Object> values = field.toggle.values;
                List<String> configurations = new ArrayList<>();
                for (String key : new String[] { "mixinJson", "earlyMixin", "lateMixin" }) {
                    String configuration = string(values, key);
                    if (configuration != null) {
                        configurations.add(configuration);
                    }
                }
                if (configurations.isEmpty()) {
                    continue;
                }
                String option = field.configName == null ? null : field.configName.string("value");
                String condition = condition(values);
                String toCompare = string(values, "toCompare");
                // Boolean conditions skip values of other types sharing the name
                boolean bool = condition.equals("TRUE") || condition.equals("FALSE");
                Option toggle = new Option(config, null, option == null ? field.name : option, bool ? "B" : null,
                        Boolean.TRUE.equals(values.get("defaultValue")), condition, toCompare == null ? "" : toCompare);
                toggles.add(new Toggle(configurations, Collections.singletonList(toggle), field.compat));
            }
        }

    }

    private static final class ToggleField extends FieldVisitor {

        private final String name;
        private final List<Map<String, Object>> compat = new ArrayList<>();

        private AnnotationValues configName, toggle;

        private ToggleField(String name) {
            super(Opcodes.ASM5);
            this.name = name;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            switch (descriptor) {
                case CONFIG_NAME_DESC:
                    return this.configName = new AnnotationValues(null);
                case TOGGLE_DESC:
                    return this.toggle = new AnnotationValues(null);
                case COMPAT_DESC:
                    return AnnotationValues.compat(this.compat);
                case COMPAT_CONTAINER_DESC:
                    return new AnnotationValues(this.compat);
                default:
                    return null;
            }
        }

    }

    // When given a compat list
    // Repeated @CompatHandling annotations nested in their container's array are collected into it
    private static final class AnnotationValues extends AnnotationVisitor {

        private final Map<String, Object> values = new HashMap<>();
        private final List<Map<String, Object>> compat;

        private AnnotationValues(List<Map<String, Object>> compat) {
            super(Opcodes.ASM5);
            this.compat = compat;
        }

        private static AnnotationValues compat(List<Map<String, Object>> compat) {
            AnnotationValues values = new AnnotationValues(compat);
            compat.add(values.values);
            return values;
        }

        @Override
        public void visit(String name, Object value) {
            this.values.put(name, value);
        }

        @Override
        public void visitEnum(String name, String descriptor, String value) {
            this.values.put(name, value);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String descriptor) {
            return this.compat != null && COMPAT_DESC.equals(descriptor) ? compat(this.compat) : null;
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            return this.compat == null ? null : new AnnotationValues(this.compat);
        }

        private String string(String key) {
            Object value = this.values.get(key);
            return value instanceof String && !((String) value).isEmpty() ? (String) value : null;
        }

    }

}
