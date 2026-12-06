package zone.rong.mixinbooter.service;

import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.launchwrapper.Launch;
import net.minecraftforge.fml.relauncher.CoreModManager;
import org.spongepowered.asm.launch.platform.container.ContainerHandleURI;
import org.spongepowered.asm.launch.platform.container.IContainerHandle;
import org.spongepowered.asm.logging.ILogger;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.obfuscation.mapping.remap.CleanroomRemapper;
import org.spongepowered.asm.service.IClassBytecodeProvider;
import org.spongepowered.asm.service.IClassProvider;
import org.spongepowered.asm.service.IClassTracker;
import org.spongepowered.asm.service.ITransformerProvider;
import org.spongepowered.asm.service.clean.InternSource;
import org.spongepowered.asm.service.mojang.AbstractMixinServiceLaunchWrapper;
import org.spongepowered.asm.service.mojang.MixinAuditFile;
import zone.rong.mixinbooter.Tags;
import zone.rong.mixinbooter.util.Environment;
import zone.rong.mixinbooter.util.Srg2NotchRemapper;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

public class MixinBooterService extends AbstractMixinServiceLaunchWrapper {

    public static final String AUDIT_PROPERTY = Tags.MOD_ID + ".auditTrail";

    private static final MixinAuditFile AUDIT_FILE = new MixinAuditFile(Tags.MOD_ID + ".log", AUDIT_PROPERTY);

    private final ClassProvider classProvider = new ClassProvider();
    private final TransformerProvider transformerProvider = new TransformerProvider();
    private final ClassLoaderUtil classLoaderUtil = new ClassLoaderUtil();
    private final BytecodeProvider bytecodeProvider = new BytecodeProvider(this.transformerProvider, this.getReEntranceLock(), this.classLoaderUtil);
    private final UnaryOperator<String> interner = createInterner();

    private boolean initialized;

    /** The shared mixin log, also written to by {@link ClassLoadTracer} and the teeing {@link org.spongepowered.asm.service.mojang.Log4j2AuditingAdapter}. */
    public static MixinAuditFile auditFile() {
        return AUDIT_FILE;
    }

    @Override
    public String getName() {
        return Tags.MOD_NAME;
    }

    @Override
    protected boolean isDevelopment() {
        return Environment.inDev();
    }

    @Override
    public String getSideName() {
        return Environment.side();
    }

    @Override
    protected MixinAuditFile createAuditLog() {
        return AUDIT_FILE;
    }

    @Override
    public IClassProvider getClassProvider() {
        return this.classProvider;
    }

    @Override
    public IClassBytecodeProvider getBytecodeProvider() {
        return this.bytecodeProvider;
    }

    @Override
    public ITransformerProvider getTransformerProvider() {
        return this.transformerProvider;
    }

    @Override
    public IClassTracker getClassTracker() {
        return this.classLoaderUtil;
    }

    @Override
    protected void onRefresh() {
        this.transformerProvider.refreshDelegatedTransformers();
    }

    @Override
    public void beginPhase() {
        super.beginPhase();
        if (MixinEnvironment.Phase.INIT.hasReached()) {
            InitPhaseTrigger.uninstall();
        }
    }

    /**
     * Advances to {@link MixinEnvironment.Phase#INIT INIT}, called by {@link InitPhaseTrigger} from within
     * {@code FMLDeobfTweaker}. A no-op if the environment has already moved past it.
     */
    void gotoInitPhase() {
        if (this.phaseTransitioner != null) {
            this.phaseTransitioner.accept(MixinEnvironment.Phase.INIT);
        }
    }

    @Override
    public void init() {
        if (this.initialized) {
            return;
        }
        this.initialized = true;
        super.init();
        this.getTransformerProvider().addTransformerExclusion("zone.rong.mixinbooter.service.ClassLoadTracer");
        MixinEnvironment env = MixinEnvironment.getDefaultEnvironment();
        env.getRemappers().add(new CleanroomRemapper<>(new Srg2NotchRemapper()));
        if (Environment.inDev()) { // RFG
            Mixins.addConfiguration("mixin.mixinbooter.init.json");
        }
    }

    @Override
    public byte[] redefineClass(String name, byte[] bytes) {
        try {
            return this.bytecodeProvider.redefineClass(name, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public UnaryOperator<String> getStringInterner(InternSource source) {
        return this.interner;
    }

    private static UnaryOperator<String> createInterner() {
        // Only 1.12.2 ships ObjectOpenHashSet, 1.9 to 1.11.2 ship a cut-down fastutil and 1.8.9 none
        try {
            Class.forName("it.unimi.dsi.fastutil.objects.ObjectOpenHashSet", false, MixinBooterService.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            Interner<String> interner = Interners.newStrongInterner();
            return interner::intern;
        }
        return new StringPool();
    }

    @Override
    public Collection<IContainerHandle> getMixinContainers() {
        List<IContainerHandle> containers = new ArrayList<>();
        List<File> jars = ModDiscoverer.manifestMixinJars();
        if (jars.isEmpty()) {
            return containers;
        }
        ILogger logger = getLogger(Tags.MOD_NAME);
        Set<String> existingJars = new HashSet<>(ModDiscoverer.getIgnoredMods());
        existingJars.addAll(CoreModManager.getReparseableCoremods());
        for (File jar : jars) {
            containers.add(new ContainerHandleURI(jar.toURI()));
            if (existingJars.contains(jar.getName())) {
                continue;
            }
            try {
                Launch.classLoader.addURL(jar.toURI().toURL());
                if (ModDiscoverer.isModDirMixinJar(jar)) {
                    CoreModManager.getReparseableCoremods().add(jar.getName());
                }
                logger.info("Added {} to the classloader to process its mixin manifest attributes.", jar.getName());
            } catch (Exception e) {
                logger.error("Failed to add {} to the classloader to process its mixin manifest attributes.", jar.getName(), e);
            }
        }
        return containers;
    }

    @Override
    protected String resolveSourceId(URI source) {
        if ("file".equals(source.getScheme())) {
            try {
                return ModDiscoverer.getModFromSource(new File(source));
            } catch (IllegalArgumentException ignored) { }
        }
        return null;
    }

    @Override
    public IContainerHandle getPrimaryContainer() {
        InitPhaseTrigger.install();
        return super.getPrimaryContainer();
    }

    // Kept apart so ObjectOpenHashSet only loads when it exists
    private static final class StringPool implements UnaryOperator<String> {

        private final ObjectOpenHashSet<String> strings = new ObjectOpenHashSet<>();

        @Override
        public synchronized String apply(String string) {
            return this.strings.addOrGet(string);
        }

    }

}
