package wtf.onetap.mixin.render;

import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import wtf.onetap.module.render.TalismanIndication;

@Mixin(ItemModelResolver.class)
public class ItemModelResolverMixin {
   @ModifyVariable(method = "updateForTopItem", at = @At("HEAD"), argsOnly = true)
   private ItemStack replaceTalismanModel(ItemStack stack) {
      return TalismanIndication.transformStack(stack);
   }
}
