package zone.rong.mixinbooter.test.mixin.plugin;

import fermiumbooter.annotations.MixinConfig;
import net.minecraft.client.Minecraft;
import org.apache.logging.log4j.LogManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import zone.rong.mixinbooter.Tags;

@Mixin(value = Minecraft.class)
@MixinConfig.CompatHandling(modid = "mixinbooter", desired = false, reason = "Expected to be disabled")
public class PluginIncompatibleTestMixin {

    @Inject(method = "<init>", at = @At("HEAD"))
    private static void onInit(CallbackInfo ci) {
        LogManager.getLogger(Tags.MOD_NAME + "|PluginIncompatibleTestMixin").error("Failure, it is incompatible.");
    }

}
