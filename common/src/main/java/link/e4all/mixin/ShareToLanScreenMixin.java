package link.e4all.mixin;

import link.e4all.ScreenWidgetHelper;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(net.minecraft.client.gui.screens.ShareToLanScreen.class)
public abstract class ShareToLanScreenMixin extends Screen {
    @Unique
    private Object e4all$button = null;
    @Unique
    private Object e4all$settingsButton = null;

    protected ShareToLanScreenMixin(Component component) {
        super(component);
    }

    @Inject(method = {"init", "method_25426", "m_7856_"}, at = @At("TAIL"), require = 0, remap = false)
    private void e4all$onInit(CallbackInfo ci) {
        this.e4all$button = ScreenWidgetHelper.updateOrCreateOnlineModeButton(this, this.e4all$button, "ShareToLanScreen");
        this.e4all$settingsButton = ScreenWidgetHelper.updateOrCreateServerSettingsButton(this, this.e4all$settingsButton, "ShareToLanScreen");
    }

    @Inject(method = {"repositionElements", "method_48413"}, at = @At("TAIL"), require = 0, remap = false)
    private void e4all$onReposition(CallbackInfo ci) {
        this.e4all$button = ScreenWidgetHelper.updateOrCreateOnlineModeButton(this, this.e4all$button, "ShareToLanScreen");
        this.e4all$settingsButton = ScreenWidgetHelper.updateOrCreateServerSettingsButton(this, this.e4all$settingsButton, "ShareToLanScreen");
    }
}
