package link.e4mc.mixin;

import link.e4mc.Config;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiShareToLan;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiShareToLan.class)
public abstract class GuiShareToLanMixin extends GuiScreen {
    private static final int E4ALL_ONLINE_MODE_BUTTON = 41042;

    @Inject(method = "initGui", at = @At("TAIL"))
    private void e4all$addOnlineModeButton(CallbackInfo ci) {
        this.buttonList.add(
                new GuiButton(E4ALL_ONLINE_MODE_BUTTON, this.width / 2 - 100,
                this.height / 4 + 72, 200, 20, e4all$label()));
    }

    @Inject(method = "actionPerformed", at = @At("HEAD"))
    private void e4all$toggleOnlineMode(GuiButton button, CallbackInfo ci) {
        if (button.id == E4ALL_ONLINE_MODE_BUTTON) {
            boolean offline = !Config.INSTANCE.offlineMode.value();
            Config.INSTANCE.offlineMode.setValue(offline);
            // Don't mutate server online-mode here, it will be applied when LAN actually publishes.
            // Minecraft.getMinecraft().getIntegratedServer().setOnlineMode(!offline);
            button.displayString = e4all$label();
        }
    }

    private static String e4all$label() {
        return "Online Mode: " + (Config.INSTANCE.offlineMode.value() ? "OFF" : "ON");
    }
}
