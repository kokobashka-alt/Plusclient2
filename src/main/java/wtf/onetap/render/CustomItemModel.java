package wtf.onetap.render;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.resources.Identifier;

public class CustomItemModel {
   public final Identifier prettyModel;
   public final Identifier simpleModel;
   public final List<ModelModifierEntry> attributes;

   public CustomItemModel(Identifier prettyModel, Identifier simpleModel, List<ModelModifierEntry> attributes) {
      this.prettyModel = prettyModel;
      this.simpleModel = simpleModel;
      this.attributes = attributes;
   }

   public Identifier prettyModel() {
      return this.prettyModel;
   }

   public Identifier simpleModel() {
      return this.simpleModel;
   }

   public List<ModelModifierEntry> attributes() {
      return this.attributes;
   }

   public Identifier getModel(boolean simple) {
      return simple ? this.simpleModel : this.prettyModel;
   }

   public boolean matches(List<ModelModifierEntry> list) {
      if (this.attributes.size() != list.size()) {
         return false;
      }
      List<ModelModifierEntry> remaining = new ArrayList<>(list);
      for (ModelModifierEntry entry : this.attributes) {
         int idx = remaining.indexOf(entry);
         if (idx < 0) {
            return false;
         }
         remaining.remove(idx);
      }
      return remaining.isEmpty();
   }
}
