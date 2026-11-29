package wtf.onetap.module;

import wtf.onetap.annotation.ModuleInformation;
import wtf.onetap.render.WingType;
import wtf.onetap.setting.BooleanSetting;
import wtf.onetap.setting.ModeSetting;

/**
 * Character cosmetics drawn on visible players: wings and the Santa hat. Held items will be added to this module
 * as their own settings.
 */
@ModuleInformation(name = "Cosmetics", description = "Косметика персонажа: крылья и санта-шапка", category = Category.RENDER)
public final class Cosmetics extends Module {
   public final BooleanSetting wings = new BooleanSetting("Крылья", true).build();
   public final ModeSetting wingType = new ModeSetting("Тип крыльев", WingType.ANGEL.getDisplayName(), WingType.getDisplayNames()).build();
   public final BooleanSetting santaHat = new BooleanSetting("Санта-шапка", false).build();
   public final BooleanSetting santaHatFriends = new BooleanSetting("Санта-шапка: друзьям", false).build();

   public boolean isWingsOn() {
      return this.wings.getValue();
   }

   public WingType getWingType() {
      return WingType.fromDisplayName(this.wingType.getValue());
   }

   public boolean isSantaHatOn() {
      return this.santaHat.getValue();
   }

   public boolean isSantaHatForFriends() {
      return this.santaHatFriends.getValue();
   }
}
