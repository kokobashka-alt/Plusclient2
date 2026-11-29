package wtf.onetap.render;

import net.minecraft.resources.Identifier;

/**
 * Wing variants. Each variant has a display name, a texture under assets/onetap/textures/wings/ and a model family
 * that decides which model and which animator it uses.
 */
public enum WingType {
   ANGEL("Ангел", "angel", ModelFamily.AVIAN),
   PARROT("Попугай", "parrot", ModelFamily.AVIAN),
   BAT("Летучая мышь", "bat", ModelFamily.AVIAN),
   DRAGON("Дракон", "dragon", ModelFamily.AVIAN),
   EVIL("Демон", "evil", ModelFamily.AVIAN),
   FIRE("Огонь", "fire", ModelFamily.AVIAN),
   METALLIC("Металл", "metallic", ModelFamily.AVIAN),
   GOD("Бог", "god", ModelFamily.AVIAN),
   BLUE_BUTTERFLY("Синяя бабочка", "blue_butterfly", ModelFamily.INSECTOID),
   MONARCH_BUTTERFLY("Бабочка монарх", "monarch_butterfly", ModelFamily.INSECTOID),
   FAIRY("Фея", "fairy", ModelFamily.INSECTOID),
   SLIME("Слизень", "slime", ModelFamily.INSECTOID),
   KANEKI_KAGUNE("Кагуне Канеки", "kaneki_kagune", ModelFamily.KAGUNE);

   private static WingModel avianModel;
   private static WingModel insectoidModel;
   private static WingModel kaguneModel;
   private static WingModel allayModel;

   private final String displayName;
   private final Identifier texture;
   private final ModelFamily modelFamily;

   WingType(String displayName, String textureName, ModelFamily modelFamily) {
      this.displayName = displayName;
      this.texture = Identifier.fromNamespaceAndPath("onetap", "textures/wings/" + textureName + "_wings.png");
      this.modelFamily = modelFamily;
   }

   public String getDisplayName() {
      return this.displayName;
   }

   public Identifier getTexture() {
      return this.texture;
   }

   public WingAnimator createAnimator() {
      return switch (this.modelFamily) {
         case AVIAN, ALLAY -> new AvianWingAnimator();
         case INSECTOID, KAGUNE -> new InsectoidWingAnimator();
      };
   }

   /** Shared model for the family. Created on first use, then reused by every wing of that family. */
   public WingModel getModel() {
      return switch (this.modelFamily) {
         case AVIAN -> {
            if (avianModel == null) {
               avianModel = new AvianWingModel();
            }

            yield avianModel;
         }
         case INSECTOID -> {
            if (insectoidModel == null) {
               insectoidModel = new InsectoidWingModel();
            }

            yield insectoidModel;
         }
         case KAGUNE -> {
            if (kaguneModel == null) {
               kaguneModel = new KaguneWingModel();
            }

            yield kaguneModel;
         }
         case ALLAY -> {
            if (allayModel == null) {
               allayModel = new AllayWingModel();
            }

            yield allayModel;
         }
      };
   }

   public static String[] getDisplayNames() {
      WingType[] types = values();
      String[] names = new String[types.length];
      for (int i = 0; i < types.length; i++) {
         names[i] = types[i].displayName;
      }

      return names;
   }

   /** Variant by its display name. Unknown names give ANGEL. */
   public static WingType fromDisplayName(String displayName) {
      for (WingType type : values()) {
         if (type.displayName.equals(displayName)) {
            return type;
         }
      }

      return ANGEL;
   }

   private enum ModelFamily {
      AVIAN,
      INSECTOID,
      KAGUNE,
      ALLAY
   }
}
