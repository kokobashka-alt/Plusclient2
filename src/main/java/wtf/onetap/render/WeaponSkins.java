package wtf.onetap.module;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import wtf.onetap.annotation.ModuleInformation;
import wtf.onetap.render.WeaponVariant;
import wtf.onetap.setting.ModeSetting;

/**
 * Replaces the model of the local player's held sword or mace with the chosen weapon skin. Other players are not
 * changed. The "Ванильный" choice keeps the original model.
 */
@ModuleInformation(name = "WeaponSkins", description = "Скины мечей и булав в руке", category = Category.RENDER)
public final class WeaponSkins extends Module {
   private static final String VANILLA = "Ванильный";

   public final ModeSetting sword = new ModeSetting("Меч", VANILLA, choices(false)).build();
   public final ModeSetting mace = new ModeSetting("Булава", VANILLA, choices(true)).build();

   /** Returns the stack with the chosen skin for the local player, or the same stack for anyone else. */
   public ItemStack applyTo(LivingEntity entity, ItemStack stack) {
      if (!this.isEnabled() || stack.isEmpty() || MINECRAFT.player == null || entity != MINECRAFT.player) {
         return stack;
      }

      WeaponVariant variant;
      if (stack.is(Items.MACE)) {
         variant = WeaponVariant.fromDisplayName(this.mace.getValue());
      } else if (stack.is(ItemTags.SWORDS)) {
         variant = WeaponVariant.fromDisplayName(this.sword.getValue());
      } else {
         return stack;
      }

      if (variant == null) {
         return stack;
      }

      ItemStack replacement = stack.copy();
      replacement.set(DataComponents.ITEM_MODEL, variant.getModelId());
      return replacement;
   }

   private static String[] choices(boolean maces) {
      List<String> names = new ArrayList<>();
      names.add(VANILLA);
      for (WeaponVariant variant : WeaponVariant.values()) {
         if (!maces || variant.isMace()) {
            names.add(variant.getDisplayName());
         }
      }

      return names.toArray(new String[0]);
   }
}
