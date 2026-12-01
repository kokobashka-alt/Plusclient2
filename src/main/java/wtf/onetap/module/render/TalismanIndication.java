package wtf.onetap.module.render;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.AttributeModifier.Operation;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.ItemAttributeModifiers.Entry;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.equipment.Equippable;
import wtf.onetap.Onetap;
import wtf.onetap.annotation.ModuleInformation;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.render.CustomItemModel;
import wtf.onetap.render.ModelModifierEntry;
import wtf.onetap.setting.BooleanSetting;
import wtf.onetap.setting.ModeSetting;

@ModuleInformation(
   name = "TalismanIndication",
   description = "Индикация талисманов и донат-брони",
   category = Category.RENDER
)
public class TalismanIndication extends Module {
   private static final Identifier CRUSHER_HELMET_MODEL = Identifier.fromNamespaceAndPath("aspectdlc", "crusher_helmet");
   private static final Identifier CRUSHER_CHESTPLATE_MODEL = Identifier.fromNamespaceAndPath("aspectdlc", "crusher_chestplate");
   private static final Identifier CRUSHER_LEGGINGS_MODEL = Identifier.fromNamespaceAndPath("aspectdlc", "crusher_leggings");
   private static final Identifier CRUSHER_BOOTS_MODEL = Identifier.fromNamespaceAndPath("aspectdlc", "crusher_boots");
   private static final Identifier THORNS_ARMOR_MODEL = Identifier.fromNamespaceAndPath("aspectdlc", "thorns_armor");

   /** Animated totem packs (name shown in the menu, resource key under assets/onetap/items/ind_<key>_<frame>.json). */
   private static final String[] PACK_NAMES = {"Тыквенная луна", "Разлом", "Призрачный страж", "Пряничный шарм", "Ночь ведьм"};
   private static final String[] PACK_KEYS = {"pumpkin", "rift", "guardian", "gingerbread", "hallowen"};
   private static final int FRAME_COUNT = 8;
   private static final long FRAME_MS = 125L;

   private static final List<CustomItemModel> TALISMANS = List.of(
      new CustomItemModel(
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_karatel0"),
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_karatel0_simple"),
         List.of(
            new ModelModifierEntry(Attributes.ATTACK_DAMAGE, Operation.ADD_VALUE, 7.0),
            new ModelModifierEntry(Attributes.MOVEMENT_SPEED, Operation.ADD_MULTIPLIED_BASE, 0.1),
            new ModelModifierEntry(Attributes.MAX_HEALTH, Operation.ADD_VALUE, -4.0)
         )
      ),
      new CustomItemModel(
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_demon"),
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_demon_simple"),
         List.of(
            new ModelModifierEntry(Attributes.ATTACK_SPEED, Operation.ADD_MULTIPLIED_BASE, 0.1),
            new ModelModifierEntry(Attributes.ATTACK_DAMAGE, Operation.ADD_VALUE, 2.5)
         )
      ),
      new CustomItemModel(
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_mraka"),
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_mraka_simple"),
         List.of(
            new ModelModifierEntry(Attributes.MAX_HEALTH, Operation.ADD_VALUE, 1.5),
            new ModelModifierEntry(Attributes.ARMOR, Operation.ADD_VALUE, 1.5)
         )
      ),
      new CustomItemModel(
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_vihrya"),
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_vihrya_simple"),
         List.of(
            new ModelModifierEntry(Attributes.MOVEMENT_SPEED, Operation.ADD_MULTIPLIED_BASE, 0.15),
            new ModelModifierEntry(Attributes.MAX_HEALTH, Operation.ADD_VALUE, 2.0),
            new ModelModifierEntry(Attributes.ATTACK_SPEED, Operation.ADD_MULTIPLIED_BASE, 0.15)
         )
      ),
      new CustomItemModel(
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_razdora"),
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_razdora_simple"),
         List.of(
            new ModelModifierEntry(Attributes.MOVEMENT_SPEED, Operation.ADD_MULTIPLIED_BASE, 0.1),
            new ModelModifierEntry(Attributes.MAX_HEALTH, Operation.ADD_VALUE, 2.0),
            new ModelModifierEntry(Attributes.ATTACK_SPEED, Operation.ADD_MULTIPLIED_BASE, 0.1),
            new ModelModifierEntry(Attributes.ARMOR, Operation.ADD_VALUE, -3.0),
            new ModelModifierEntry(Attributes.ATTACK_DAMAGE, Operation.ADD_VALUE, 4.0)
         )
      ),
      new CustomItemModel(
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_tirana"),
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_tirana_simple"),
         List.of(
            new ModelModifierEntry(Attributes.MAX_HEALTH, Operation.ADD_VALUE, -4.0),
            new ModelModifierEntry(Attributes.ARMOR, Operation.ADD_VALUE, 2.0),
            new ModelModifierEntry(Attributes.ATTACK_DAMAGE, Operation.ADD_VALUE, 2.0)
         )
      ),
      new CustomItemModel(
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_yarosti"),
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_yarosti_simple"),
         List.of(
            new ModelModifierEntry(Attributes.MAX_HEALTH, Operation.ADD_VALUE, -4.0),
            new ModelModifierEntry(Attributes.ATTACK_DAMAGE, Operation.ADD_VALUE, 5.0)
         )
      ),
      new CustomItemModel(
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_krush0"),
         Identifier.fromNamespaceAndPath("aspectdlc", "tal_krush0_simple"),
         List.of(
            new ModelModifierEntry(Attributes.ARMOR_TOUGHNESS, Operation.ADD_VALUE, 2.0),
            new ModelModifierEntry(Attributes.ARMOR, Operation.ADD_VALUE, 2.0),
            new ModelModifierEntry(Attributes.MAX_HEALTH, Operation.ADD_VALUE, 4.0),
            new ModelModifierEntry(Attributes.ATTACK_DAMAGE, Operation.ADD_VALUE, 3.0)
         )
      )
   );

   public final ModeSetting mode = new ModeSetting("Мод", "SpookyTime", "SpookyTime", "ArtyGrief").build();
   public final BooleanSetting talismanIndication = new BooleanSetting("Индикация талисманов", true).build();
   public final ModeSetting indication = new ModeSetting("Выбор индикации", "Красивый", "Красивый", "Простая")
      .visibleWhen(this.talismanIndication::getValue)
      .build();
   public final ModeSetting pack = new ModeSetting("Пак индикации", "Стандартная", "Стандартная", "Тыквенная луна", "Разлом", "Призрачный страж", "Пряничный шарм", "Ночь ведьм")
      .visibleWhen(this.talismanIndication::getValue)
      .build();
   public final BooleanSetting crusherArmorIndication = new BooleanSetting("Индикация брони круша", true).build();
   public final BooleanSetting thornsArmorIndication = new BooleanSetting("Индикация шипов", true).build();

   public static ItemStack transformStack(ItemStack stack) {
      if (Onetap.MODULE_MANAGER == null || stack == null || stack.isEmpty()) {
         return stack;
      }
      TalismanIndication module = Onetap.MODULE_MANAGER.get(TalismanIndication.class);
      return module != null && module.isEnabled() ? module.getRenderStack(stack) : stack;
   }

   public ItemStack getRenderStack(ItemStack stack) {
      if (!this.isEnabled() || stack.isEmpty()) {
         return stack;
      }

      ItemStack thornsStack = this.getThornsArmorStack(stack);
      if (thornsStack != stack) {
         return thornsStack;
      }

      ItemStack crusherStack = this.getCrusherArmorStack(stack);
      if (crusherStack != stack) {
         return crusherStack;
      }

      if (this.talismanIndication.getValue() && stack.is(Items.TOTEM_OF_UNDYING)) {
         CustomItemModel definition = this.getDefinition(stack);
         if (definition == null) {
            return stack;
         }
         String packKey = this.getPackKey();
         if (packKey != null) {
            int frame = (int) (System.currentTimeMillis() / FRAME_MS % FRAME_COUNT) + 1;
            return this.withModel(stack, Identifier.fromNamespaceAndPath("aspectdlc", "ind_" + packKey + "_" + frame));
         }
         Identifier id = definition.getModel("Простая".equals(this.indication.getValue()));
         return this.withModel(stack, id);
      }

      return stack;
   }

   private String getPackKey() {
      String selected = this.pack.getValue();
      for (int i = 0; i < PACK_NAMES.length; i++) {
         if (PACK_NAMES[i].equals(selected)) {
            return PACK_KEYS[i];
         }
      }
      return null;
   }

   private ItemStack getThornsArmorStack(ItemStack stack) {
      return this.thornsArmorIndication.getValue() && this.isThornsArmor(stack)
         ? this.withModel(stack, THORNS_ARMOR_MODEL)
         : stack;
   }

   private ItemStack getCrusherArmorStack(ItemStack stack) {
      if (this.crusherArmorIndication.getValue() && this.isCrusherArmor(stack)) {
         Identifier id = this.getCrusherArmorModel(stack);
         return id == null ? stack : this.withModel(stack, id);
      }
      return stack;
   }

   private ItemStack withModel(ItemStack stack, Identifier modelId) {
      Identifier current = stack.get(DataComponents.ITEM_MODEL);
      if (modelId.equals(current)) {
         return stack;
      }
      ItemStack copy = stack.copy();
      copy.set(DataComponents.ITEM_MODEL, modelId);
      return copy;
   }

   private Identifier getCrusherArmorModel(ItemStack stack) {
      Equippable equippable = stack.get(DataComponents.EQUIPPABLE);
      if (equippable == null || equippable.slot() == null) {
         return null;
      }
      return switch (equippable.slot()) {
         case HEAD -> CRUSHER_HELMET_MODEL;
         case CHEST -> CRUSHER_CHESTPLATE_MODEL;
         case LEGS -> CRUSHER_LEGGINGS_MODEL;
         case FEET -> CRUSHER_BOOTS_MODEL;
         default -> null;
      };
   }

   private CustomItemModel getDefinition(ItemStack stack) {
      List<ModelModifierEntry> attributes = this.getOffhandAttributes(stack);
      for (CustomItemModel item : TALISMANS) {
         if (item.matches(attributes)) {
            return item;
         }
      }
      return null;
   }

   private boolean isCrusherArmor(ItemStack stack) {
      if (MINECRAFT.level == null || stack.get(DataComponents.EQUIPPABLE) == null) {
         return false;
      }
      Registry<Enchantment> registry = MINECRAFT.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
      Holder<Enchantment> protection = registry.getOrThrow(Enchantments.PROTECTION);
      Holder<Enchantment> mending = registry.getOrThrow(Enchantments.MENDING);
      return EnchantmentHelper.getItemEnchantmentLevel(protection, stack) >= 5
         && EnchantmentHelper.getItemEnchantmentLevel(mending, stack) > 0;
   }

   private boolean isThornsArmor(ItemStack stack) {
      if (MINECRAFT.level == null || !this.isNetheriteArmor(stack)) {
         return false;
      }
      Registry<Enchantment> registry = MINECRAFT.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
      Holder<Enchantment> protection = registry.getOrThrow(Enchantments.PROTECTION);
      Holder<Enchantment> mending = registry.getOrThrow(Enchantments.MENDING);
      Holder<Enchantment> thorns = registry.getOrThrow(Enchantments.THORNS);
      return EnchantmentHelper.getItemEnchantmentLevel(protection, stack) >= 5
         && EnchantmentHelper.getItemEnchantmentLevel(mending, stack) > 0
         && EnchantmentHelper.getItemEnchantmentLevel(thorns, stack) > 0;
   }

   private boolean isNetheriteArmor(ItemStack stack) {
      return stack.is(Items.NETHERITE_HELMET)
         || stack.is(Items.NETHERITE_CHESTPLATE)
         || stack.is(Items.NETHERITE_LEGGINGS)
         || stack.is(Items.NETHERITE_BOOTS);
   }

   private List<ModelModifierEntry> getOffhandAttributes(ItemStack stack) {
      ItemAttributeModifiers modifiers = stack.get(DataComponents.ATTRIBUTE_MODIFIERS);
      if (modifiers == null) {
         return List.of();
      }
      List<ModelModifierEntry> list = new ArrayList<>();
      for (Entry entry : modifiers.modifiers()) {
         if (entry.slot().test(EquipmentSlot.OFFHAND)) {
            list.add(new ModelModifierEntry(
               entry.attribute(),
               this.normalizeOperation(entry),
               entry.modifier().amount()
            ));
         }
      }
      return list;
   }

   private Operation normalizeOperation(Entry entry) {
      boolean isSpeed = entry.attribute().equals(Attributes.MOVEMENT_SPEED)
         || entry.attribute().equals(Attributes.ATTACK_SPEED);
      if (isSpeed && entry.modifier().operation() == Operation.ADD_MULTIPLIED_TOTAL) {
         return Operation.ADD_MULTIPLIED_BASE;
      }
      return entry.modifier().operation();
   }
}
