package link.e4mc.mixin;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Screen.class)
public interface ScreenAccessor {
    // addButton is declared on Screen, not on ShareToLanScreen.
    @Invoker("addButton")
    <T extends AbstractWidget> T e4all$addButton(T button);
}
