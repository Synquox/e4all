package link.e4all.mixin;

import link.e4all.ScreenWidgetHelper;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.client.gui.screens.Screen", remap = false)
public abstract class LegacyScreenRenderGuiMixin {
    @Inject(method = {"render", "method_25394", "m_88315_"}, at = @At("HEAD"), require = 0, remap = false)
    private void e4all$renderLegacyBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        ScreenWidgetHelper.renderLegacyBackground(this, graphics);
    }
}
