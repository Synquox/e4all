package link.e4all.mixin;

import link.e4all.E4allTranslations;
import net.minecraft.locale.Language;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Language.class)
public abstract class LanguageMixin {
    @Inject(method = {"inject", "m_128114_"}, at = @At("TAIL"), require = 0)
    private static void e4all$afterInject(Language language, CallbackInfo ci) {
        E4allTranslations.onLanguageInjected(language);
    }
}
