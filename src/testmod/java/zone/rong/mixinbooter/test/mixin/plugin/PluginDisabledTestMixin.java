package zone.rong.mixinbooter.test.mixin.plugin;

import fermiumbooter.annotations.MixinConfig;
import net.minecraft.client.Minecraft;
import org.apache.logging.log4j.LogManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import zone.rong.mixinbooter.Tags;
import zone.rong.mixinbooter.test.TestMod;

@Mixin(value = Minecraft.class)
@MixinConfig.ConfigToggle(file = TestMod.MOD_ID, name = "toggleConditionTest", defaultEnabled = false,
        condition = MixinConfig.Condition.LESS, toCompare = "3")
public class PluginDisabledTestMixin {

    @Inject(method = "<init>", at = @At("HEAD"))
    private static void onInit(CallbackInfo ci) {
        LogManager.getLogger(Tags.MOD_NAME + "|PluginDisabledTestMixin").error("Failure, its toggle is off.");
    }

}
