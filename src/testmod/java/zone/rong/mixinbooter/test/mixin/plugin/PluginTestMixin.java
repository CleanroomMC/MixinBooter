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
@MixinConfig.ConfigToggle(file = TestMod.MOD_ID, name = "toggleTest", defaultEnabled = true)
@MixinConfig.ConfigToggle(file = TestMod.MOD_ID, category = "general", name = "toggleConditionTest", defaultEnabled = true,
        condition = MixinConfig.Condition.GREATER_OR_EQUAL, toCompare = "3")
@MixinConfig.CompatHandling(modid = "jei", desired = true)
public class PluginTestMixin {

    @Inject(method = "<init>", at = @At("HEAD"))
    private static void onInit(CallbackInfo ci) {
        LogManager.getLogger(Tags.MOD_NAME + "|PluginTestMixin").info("Success.");
    }

}
