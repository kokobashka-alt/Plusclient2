package wtf.onetap.render;

import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

/** The PlusClient logo, drawn as a plain texture (images/plusclient_logo.png). */
public final class PlusClientLogo {
   private static final Identifier TEXTURE = Identifier.fromNamespaceAndPath("onetap", "images/plusclient_logo.png");

   private PlusClientLogo() {
   }

   /** Draws the logo as a square of the given size with its top-left corner at (x, y). tint is ARGB, white keeps the colors. */
   public static void draw(float x, float y, float size, int tint) {
      GpuTextureView view = Minecraft.getInstance().getTextureManager().getTexture(TEXTURE).getTextureView();
      if (view != null) {
         Render2D.m_4(x, y, size, size, 0.0F, tint, view);
      }
   }
}
