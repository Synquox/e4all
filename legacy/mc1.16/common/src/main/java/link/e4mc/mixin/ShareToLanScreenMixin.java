package link.e4mc.mixin;

import link.e4mc.Config;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ShareToLanScreen;
import net.minecraft.network.chat.TextComponent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ShareToLanScreen.class)
public abstract class ShareToLanScreenMixin {
    @Inject(method = "init", at = @At("TAIL"))
    private void e4all$addOnlineModeButton(CallbackInfo ci) {
        ShareToLanScreen screen = (ShareToLanScreen) (Object) this;
        ((ScreenAccessor) this).e4all$addButton(new Button(
                screen.width / 2 - 100, screen.height / 4 + 72, 200, 20, e4all$label(), button -> {
                    boolean offline = !Config.INSTANCE.offlineMode.value();
                    Config.INSTANCE.offlineMode.setValue(offline);
                    // Don't mutate server online-mode here, it will be applied when LAN actually publishes.
                    // Minecraft.getInstance().getSingleplayerServer().setUsesAuthentication(!offline);
                    button.setMessage(e4all$label());
                }));
    }

    private static TextComponent e4all$label() {
        return new TextComponent("Online Mode: " + (Config.INSTANCE.offlineMode.value() ? "OFF" : "ON"));
    }
}
