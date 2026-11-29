package wtf.onetap.render;

import net.minecraft.resources.Identifier;

/**
 * Weapon skins. Each variant is an item definition under assets/onetap/items/. Choosing a variant replaces the model
 * of a held sword or mace with that definition. The mace flag marks the variants offered for maces.
 */
public enum WeaponVariant {
   RW_AXE("RW axe", "rw_axe", false),
   RW_EASTER_SWORD("RW easter sword", "rw_easter_sword", false),
   RW_LOLLYPOP("RW lollypop", "rw_lollypop", false),
   RW_MAGE("RW mage", "rw_mage", false),
   RW_SCYTHE("RW scythe", "rw_scythe", false),
   RW_TECHNO_SWORD("RW techno sword", "rw_techno_sword", false),
   RW_TRIDENT("RW trident", "rw_trident", false),
   NOVA_BAGUETTE("Хрустящий аргумент", "nova_baguette", false),
   NOVA_BONE_CLUB("Реликт титана", "nova_bone_club", true),
   NOVA_CANDY_CANE("Карамельный крюк", "nova_candy_cane", false),
   NOVA_CRYSTAL_SWORD("Осколок призмы", "nova_crystal_sword", false),
   NOVA_ENERGY_SABER("Импульсный клинок", "nova_energy_saber", false),
   NOVA_FISH_SWORD("Глубинный трофей", "nova_fish_sword", false),
   NOVA_FLAME_SWORD("Жар-перо", "nova_flame_sword", false),
   NOVA_FROST_BLADE("Полярный осколок", "nova_frost_blade", false),
   NOVA_KATANA_BLADE("Стальной лепесток", "nova_katana_blade", false),
   NOVA_MORNING_STAR("Шипастая комета", "nova_morning_star", true),
   NOVA_PIRATE_CUTLASS("Абордажный рассвет", "nova_pirate_cutlass", false),
   NOVA_REAPER_SCYTHE("Серп сумерек", "nova_reaper_scythe", false),
   NOVA_ROYAL_SCEPTER("Скипетр созвездий", "nova_royal_scepter", false),
   NOVA_SAKURA_BRANCH("Ветвь весны", "nova_sakura_branch", false),
   NOVA_SEA_TRIDENT("Зубец прилива", "nova_sea_trident", false),
   NOVA_SQUEAKY_HAMMER("Пружинный молот", "nova_squeaky_hammer", true),
   NOVA_THUNDER_HAMMER("Громовой раскат", "nova_thunder_hammer", true),
   NOVA_VIKING_AXE("Северный раскол", "nova_viking_axe", false),
   NOVA_WITCH_BROOM("Метла лунного ветра", "nova_witch_broom", false),
   EXCALIBUR("Excalibur", "excalibur", false),
   KATANA("Katana", "katana", false),
   MJOLNIR("Mjolnir", "mjolnir", true),
   MASAMUNE("Masamune", "masamune", false),
   MURAMASA("Muramasa", "muramasa", false),
   LONGSWORD("Longsword", "longsword", false),
   SABRE("Sabre", "sabre", false),
   WAKIZASHI("Wakizashi", "wakizashi", false),
   ESTOC("Estoc", "estoc", false),
   EMBERBLADE("Emberblade", "emberblade", false),
   FROSTBLADE("Frostblade", "frostblade", false),
   STORMBRINGER("Stormbringer", "stormbringer", false);

   private final String displayName;
   private final Identifier modelId;
   private final boolean mace;

   WeaponVariant(String displayName, String itemName, boolean mace) {
      this.displayName = displayName;
      this.modelId = Identifier.fromNamespaceAndPath("onetap", itemName);
      this.mace = mace;
   }

   public String getDisplayName() {
      return this.displayName;
   }

   public Identifier getModelId() {
      return this.modelId;
   }

   public boolean isMace() {
      return this.mace;
   }

   /** Variant by its display name, or null when no variant has that name. */
   public static WeaponVariant fromDisplayName(String displayName) {
      for (WeaponVariant variant : values()) {
         if (variant.displayName.equals(displayName)) {
            return variant;
         }
      }

      return null;
   }
}
