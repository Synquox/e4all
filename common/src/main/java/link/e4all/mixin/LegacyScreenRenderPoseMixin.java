package link.e4all.mixin;

import link.e4all.ScreenWidgetHelper;
import net.minecraft.client.gui.screens.Screen;
import com.mojang.blaze3d.vertex.PoseStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.client.gui.screens.Screen", remap = false)
public abstract class LegacyScreenRenderPoseMixin {
    @Inject(method = {"render", "method_25394", "m_6305_", "m_86412_"}, at = @At("HEAD"), require = 0, remap = false)
    private void e4all$renderLegacyBackground(PoseStack poseStack, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        ScreenWidgetHelper.renderLegacyBackground(this, poseStack);
    }
}
