package wtf.onetap.render;

import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier.Operation;

public class ModelModifierEntry {
   public final Holder<Attribute> attribute;
   public final Operation operation;
   public final double value;

   public ModelModifierEntry(Holder<Attribute> attribute, Operation operation, double value) {
      this.attribute = attribute;
      this.operation = operation;
      this.value = value;
   }

   public Holder<Attribute> attribute() {
      return this.attribute;
   }

   public Operation operation() {
      return this.operation;
   }

   public double value() {
      return this.value;
   }

   @Override
   public boolean equals(Object obj) {
      if (this == obj) {
         return true;
      }
      if (!(obj instanceof ModelModifierEntry other)) {
         return false;
      }
      return this.attribute.equals(other.attribute)
         && this.operation == other.operation
         && Math.abs(this.value - other.value) < 1.0E-6;
   }

   @Override
   public int hashCode() {
      long scaled = Math.round(this.value * 1000000.0);
      int hash = this.attribute.hashCode();
      hash = 31 * hash + this.operation.hashCode();
      return 31 * hash + Long.hashCode(scaled);
   }
}
