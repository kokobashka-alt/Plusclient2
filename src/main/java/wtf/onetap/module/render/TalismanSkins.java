package wtf.onetap.module.render;

import java.lang.reflect.Constructor;
import net.minecraft.client.gui.screens.Screen;
import wtf.onetap.annotation.EventTarget;
import wtf.onetap.annotation.ModuleInformation;
import wtf.onetap.event.MouseClickEvent;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.util.ChatUtil;
import wtf.onetap.util.MinecraftAccess;

/**
 * Talisman skins menu. The skins themselves come from the bundled talismanskins mod (libs/nested);
 * this module only opens its gallery screen on right click when no other screen is open.
 * The bundled mod is compiled against intermediary names, so the gallery is created by reflection
 * and only used as a Screen at runtime, after Fabric has remapped it.
 */
@ModuleInformation(name = "TalismanSkins", description = "ПКМ открывает меню смены талисманов", category = Category.RENDER)
public class TalismanSkins extends Module {
   private static final String GALLERY = "dev.talismanskins.gui.GalleryScreen";
   private static final int BUTTON_RIGHT = 1;
   private static final int ACTION_PRESS = 1;

   @EventTarget
   private void onMouseClick(MouseClickEvent event) {
      if (!this.isEnabled() || event.getButton() != BUTTON_RIGHT || event.getAction() != ACTION_PRESS) {
         return;
      }
      if (MinecraftAccess.MINECRAFT.player == null || MinecraftAccess.MINECRAFT.gui.screen() != null) {
         return;
      }
      Screen gallery = this.openGallery();
      if (gallery == null) {
         return;
      }
      event.cancel();
      MinecraftAccess.MINECRAFT.gui.setScreen(gallery);
   }

   private Screen openGallery() {
      try {
         Class<?> type = Class.forName(GALLERY, true, TalismanSkins.class.getClassLoader());
         Constructor<?> constructor = type.getDeclaredConstructor();
         Object screen = constructor.newInstance();
         if (screen instanceof Screen gallery) {
            return gallery;
         }
         ChatUtil.log("TalismanSkins: меню не является экраном, мод не переназначился");
      } catch (ReflectiveOperationException | LinkageError e) {
         ChatUtil.log("TalismanSkins: мод talismanskins не загружен (" + e.getClass().getSimpleName() + ")");
      }
      return null;
   }
}
