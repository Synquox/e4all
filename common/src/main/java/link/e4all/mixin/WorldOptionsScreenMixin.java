package link.e4all.mixin;

import link.e4all.Config;
import link.e4all.E4allClient;
import link.e4all.Mirror;
import link.e4all.ScreenWidgetHelper;
import link.e4all.servers.HostSettingsScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = {
        "net.minecraft.client.gui.screens.WorldOptionsScreen"
}, remap = false)
public abstract class WorldOptionsScreenMixin extends Screen {
    protected WorldOptionsScreenMixin(Component component) {
        super(component);
    }

    @Inject(method = "multiplayerOptions", at = @At("TAIL"), require = 0)
    private void e4all$addMultiplayerOnlineModeOption(LinearLayout linearLayout, IntegratedServer server, CallbackInfo ci) {
        try {
            Component buttonText = ScreenWidgetHelper.getOnlineModeButtonText();

            Button.OnPress onPress = button -> {
                ScreenWidgetHelper.cycleOnlineModeState();
                button.setMessage(ScreenWidgetHelper.getOnlineModeButtonText());
                ScreenWidgetHelper.applyOnlineModeTooltip(button);
            };

            Button button = Button.builder(buttonText, onPress)
                    .width(308)
                    .build();
            ScreenWidgetHelper.applyOnlineModeTooltip(button);

            linearLayout.addChild(button);

            Button settingsButton = Button.builder(
                    Mirror.translatable("text.e4all_minecraft.servers.button.settings"),
                    b -> ScreenWidgetHelper.setScreen(new HostSettingsScreen(this))
            ).width(308).build();
            linearLayout.addChild(settingsButton);
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("[e4all] Failed to add e4all buttons to WorldOptionsScreen", t);
        }
    }
}
